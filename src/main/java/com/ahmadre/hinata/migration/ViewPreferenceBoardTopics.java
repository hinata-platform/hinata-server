package com.ahmadre.hinata.migration;

import com.ahmadre.hinata.me.ViewPreferenceService;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.UpdateOneModel;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One-time step of the update that keeps one board view choice for every board: the choices an
 * account made board by board ({@code board:<id>:grouping}) become one per topic
 * ({@code board:grouping}). A topic the account already holds keeps its value; otherwise the value
 * chosen on the most boards wins, the smaller name on a tie. The per-board entries go. Only
 * accounts holding such an entry are read, and they are written in batches.
 *
 * <p>Runs once (a marker in {@code migrations}) and never fails the start; run again, it finds
 * nothing left to do.
 */
@Slf4j
@Component
@Order(51)
@RequiredArgsConstructor
public class ViewPreferenceBoardTopics implements ApplicationRunner {

	static final String MARKER_ID = "view-preference-board-topics";

	private static final String FIELD = "viewPreferences";

	/** Accounts written in one round trip. */
	private static final int BATCH = 200;

	private final MigrationMarkers markers;
	private final MongoTemplate mongo;

	@Override
	public void run(ApplicationArguments args) {
		if (markers.done(MARKER_ID)) {
			return;
		}
		try {
			int accounts = merge();
			markers.markDone(MARKER_ID, new Document("accounts", accounts));
			log.info("Board view choices of {} accounts kept per topic", accounts);
		}
		catch (RuntimeException ex) {
			log.error("Keeping the board view choices per topic failed, retried at the next start: {}",
					ex.getMessage());
		}
	}

	/** Rewrites every account holding a choice per board, in batches; how many. */
	private int merge() {
		MongoCollection<Document> users = mongo.getCollection(mongo.getCollectionName(User.class));
		// Only accounts with a key per board come back; the rest stay on the server.
		Document perBoard = new Document("$expr", new Document("$anyElementTrue", List.of(new Document("$map",
				new Document("input", new Document("$objectToArray", new Document("$ifNull",
						List.of("$" + FIELD, new Document()))))
						.append("in", new Document("$regexMatch", new Document("input", "$$this.k")
								.append("regex", "^" + ViewPreferenceService.PER_BOARD.pattern() + "$")))))));
		List<UpdateOneModel<Document>> batch = new ArrayList<>();
		int rewritten = 0;
		try (MongoCursor<Document> accounts = users.find(perBoard).projection(new Document(FIELD, 1)).iterator()) {
			while (accounts.hasNext()) {
				Document account = accounts.next();
				if (!(account.get(FIELD) instanceof Document choices)) continue;
				List<Document> update = update(choices);
				if (update == null) continue;
				batch.add(new UpdateOneModel<>(new Document("_id", account.get("_id")), update));
				if (batch.size() == BATCH) {
					rewritten += write(users, batch);
				}
			}
		}
		return rewritten + write(users, batch);
	}

	private static int write(MongoCollection<Document> users, List<UpdateOneModel<Document>> batch) {
		if (batch.isEmpty()) return 0;
		int written = users.bulkWrite(batch, new BulkWriteOptions().ordered(false)).getMatchedCount();
		batch.clear();
		return written;
	}

	/**
	 * The update that keeps [choices] per topic, or null when none is per board: each topic set to
	 * the winner unless the account holds it by then (a choice made meanwhile stands), and the
	 * entries per board removed, in one pipeline the server applies atomically.
	 */
	static List<Document> update(Document choices) {
		Map<String, Map<String, Integer>> votes = new TreeMap<>();
		List<String> gone = new ArrayList<>();
		for (Map.Entry<String, Object> choice : choices.entrySet()) {
			String topic = ViewPreferenceService.topicKey(choice.getKey());
			if (topic.equals(choice.getKey())) continue;
			gone.add(FIELD + "." + choice.getKey());
			if (choice.getValue() instanceof String value) {
				votes.computeIfAbsent(topic, t -> new HashMap<>()).merge(value, 1, Integer::sum);
			}
		}
		if (gone.isEmpty()) return null;
		Document set = new Document();
		votes.forEach((topic, counts) -> {
			if (choices.containsKey(topic)) return;
			counts.entrySet().stream()
					.min(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
							.thenComparing(Map.Entry.comparingByKey()))
					.ifPresent(winner -> set.append(FIELD + "." + topic, new Document("$ifNull",
							List.of("$" + FIELD + "." + topic, new Document("$literal", winner.getKey())))));
		});
		List<Document> pipeline = new ArrayList<>();
		if (!set.isEmpty()) pipeline.add(new Document("$set", set));
		pipeline.add(new Document("$unset", gone));
		return pipeline;
	}
}
