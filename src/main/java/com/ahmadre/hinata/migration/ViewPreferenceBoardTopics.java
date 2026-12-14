package com.ahmadre.hinata.migration;

import com.ahmadre.hinata.me.ViewPreferenceService;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * One-time step of the update that keeps one board view choice for every board: the choices an
 * account made board by board ({@code board:<id>:grouping}) become one per topic
 * ({@code board:grouping}). A topic the account already holds keeps its value; otherwise the value
 * chosen on the most boards wins, the smaller name on a tie. The per-board entries go.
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

	/** Rewrites every account holding a choice per board; how many. */
	private int merge() {
		String collection = mongo.getCollectionName(User.class);
		Query query = Query.query(Criteria.where("viewPreferences").exists(true));
		query.fields().include("viewPreferences");
		int rewritten = 0;
		try (Stream<Document> accounts = mongo.stream(query, Document.class, collection)) {
			for (Document account : (Iterable<Document>) accounts::iterator) {
				if (!(account.get("viewPreferences") instanceof Document choices)) continue;
				Update update = update(choices);
				if (update == null) continue;
				mongo.updateFirst(Query.query(Criteria.where("_id").is(account.get("_id"))), update, collection);
				rewritten++;
			}
		}
		return rewritten;
	}

	/** The update that keeps [choices] per topic, or null when none is per board. */
	static Update update(Document choices) {
		Map<String, Map<String, Integer>> votes = new TreeMap<>();
		Update update = new Update();
		boolean perBoard = false;
		for (Map.Entry<String, Object> choice : choices.entrySet()) {
			String topic = ViewPreferenceService.topicKey(choice.getKey());
			if (topic.equals(choice.getKey())) continue;
			perBoard = true;
			update.unset("viewPreferences." + choice.getKey());
			if (choice.getValue() instanceof String value) {
				votes.computeIfAbsent(topic, t -> new HashMap<>()).merge(value, 1, Integer::sum);
			}
		}
		if (!perBoard) return null;
		votes.forEach((topic, counts) -> {
			if (choices.containsKey(topic)) return;
			counts.entrySet().stream()
					.min(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
							.thenComparing(Map.Entry.comparingByKey()))
					.ifPresent(winner -> update.set("viewPreferences." + topic, winner.getKey()));
		});
		return update;
	}
}
