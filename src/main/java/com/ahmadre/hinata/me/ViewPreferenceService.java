package com.ahmadre.hinata.me;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.AggregationExpression;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a person last chose to look at each page of the app (HP-39): the board grouped by epic,
 * the issue list sorted by priority, the calendar on its month. The app names the pages and the
 * choices; the server keeps them so every device opens the way the person left it.
 *
 * <p>Every write is one atomic update of the person's own document, a {@code $set} or
 * {@code $unset} per key, so two writes of this endpoint changing two pages at once never lose
 * each other's choice. A code path that saves the whole user document from an older read can still
 * put back an older map; that costs a page layout, nothing more. Keys and values are short words
 * from a narrow alphabet: a key becomes a field path, so a dot or a dollar sign must never reach
 * the update, and a value is only ever a name the app knows.
 *
 * <p>A board choice holds for every board: one key per topic ({@code board:grouping},
 * {@code board:view}, {@code board:sprintTab}). Apps before 11.3.1 name a board's choice by the
 * board ({@code board:<id>:grouping}); such a write is kept under the topic's key, so no account
 * gathers an entry per board again, and a write of a topic forgets whatever entries of it the
 * account still holds per board. See {@link #topicKey}. Such an app reads the answer to its write
 * as what the account holds, so the answer names its board's key too; on its next start it finds
 * no key per board and opens boards on their default until it is updated.
 */
@Service
@RequiredArgsConstructor
public class ViewPreferenceService {

	/**
	 * Choices one person may hold: well above the pages there are, and a bound on the document,
	 * which every authenticated request reads.
	 */
	public static final int MAX_ENTRIES = 200;

	/** Keys one request may change: a burst of switches, never the whole map. */
	public static final int MAX_CHANGES = 50;

	/**
	 * A page and what about it: words of letters and digits joined by {@code :}, {@code -} or
	 * {@code _}, starting with a lower-case letter, such as {@code board:grouping}.
	 */
	static final Pattern KEY = Pattern.compile("[a-z][A-Za-z0-9]*(?:[:_-][A-Za-z0-9]+)*");

	static final int MAX_KEY_LENGTH = 96;

	/** A board choice named by its board, as apps before 11.3.1 write it: its topic. */
	public static final Pattern PER_BOARD = Pattern.compile("board:[A-Za-z0-9_-]+:(view|grouping|sprintTab)");

	/** A choice the app knows by name: {@code epic}, {@code updatedDesc}, {@code month}. */
	static final Pattern VALUE = Pattern.compile("[A-Za-z0-9_-]+");

	static final int MAX_VALUE_LENGTH = 48;

	static final String FIELD = "viewPreferences";

	private final MongoTemplate mongo;

	/** What [user] chose, sorted by key. */
	public Map<String, String> of(User user) {
		return new TreeMap<>(user.getViewPreferences());
	}

	/**
	 * Applies [changes] to [user]'s choices: a value sets its key, {@code null} forgets it. Keys
	 * the request does not name keep their value.
	 *
	 * @return every choice the person holds afterwards
	 * @throws ApiException 400 {@code error.viewPreferences.invalid} for an empty request, too
	 *                      many changes or a key or value outside its alphabet, 409
	 *                      {@code error.viewPreferences.tooMany} when the choices held afterwards
	 *                      would pass {@link #MAX_ENTRIES}; keys the request forgets make room
	 *                      for the ones it adds
	 */
	public Map<String, String> apply(User user, Map<String, String> changes) {
		if (changes == null || changes.isEmpty() || changes.size() > MAX_CHANGES) {
			throw ApiException.badRequest("error.viewPreferences.invalid");
		}
		// Validated as sent, kept under the topic's key; two boards' choices of one request that
		// land on one key leave the one the request names last.
		Map<String, String> kept = new LinkedHashMap<>();
		for (Map.Entry<String, String> change : changes.entrySet()) {
			String value = change.getValue();
			if (!validKey(change.getKey()) || (value != null && !validValue(value))) {
				throw ApiException.badRequest("error.viewPreferences.invalid");
			}
			kept.put(topicKey(change.getKey()), value);
		}
		Update update = new Update();
		List<String> setKeys = new ArrayList<>();
		List<String> unsetKeys = new ArrayList<>();
		kept.forEach((key, value) -> {
			if (value == null) {
				update.unset(FIELD + "." + key);
				unsetKeys.add(key);
			} else {
				update.set(FIELD + "." + key, value);
				setKeys.add(key);
			}
		});
		// A topic written forgets the entries per board the account still holds of it: left by a
		// write before the update merged them, or put back by a save of an older read.
		Map<String, String> held = user.getViewPreferences();
		for (String heldKey : held.keySet()) {
			if (!topicKey(heldKey).equals(heldKey) && kept.containsKey(topicKey(heldKey))) {
				update.unset(FIELD + "." + heldKey);
				unsetKeys.add(heldKey);
			}
		}
		Set<String> heldAfter = new HashSet<>(held.keySet());
		heldAfter.addAll(setKeys);
		unsetKeys.forEach(heldAfter::remove);
		// An account past the bound (a save of an older read) may still change what it holds.
		if (heldAfter.size() > MAX_ENTRIES && heldAfter.size() > held.size()) {
			throw ApiException.conflict("error.viewPreferences.tooMany", MAX_ENTRIES);
		}
		Criteria mine = Criteria.where("_id").is(user.getId());
		if (!setKeys.isEmpty()) {
			// The bound is checked again by the update itself, against the document as it is
			// then: the request's copy of the account may be older than another device's write.
			mine = mine.andOperator(Criteria.expr(sizeAfter(setKeys, unsetKeys)));
		}
		Query query = Query.query(mine);
		// Only the map comes back: the rest of the user (and its encrypted fields) stays put.
		query.fields().include(FIELD);
		Document saved = mongo.findAndModify(query, update, FindAndModifyOptions.options().returnNew(true),
				Document.class, mongo.getCollectionName(User.class));
		if (saved == null) throw ApiException.conflict("error.viewPreferences.tooMany", MAX_ENTRIES);
		Map<String, String> after = new TreeMap<>();
		if (saved.get(FIELD) instanceof Document map) {
			map.forEach((key, value) -> {
				if (value instanceof String text) after.put(key, text);
			});
		}
		// An app before 11.3.1 takes the answer for what the account holds: the board key it wrote
		// comes back with its topic's value, or its choice would seem undone. Never stored.
		changes.keySet().forEach(sent -> {
			String topic = topicKey(sent);
			if (!topic.equals(sent) && after.containsKey(topic)) after.put(sent, after.get(topic));
		});
		return after;
	}

	/**
	 * The key a board choice is kept under: {@code board:<id>:<topic>}, as apps before 11.3.1 name
	 * it, becomes {@code board:<topic>}; every other key stays as it is.
	 */
	public static String topicKey(String key) {
		Matcher perBoard = PER_BOARD.matcher(key);
		return perBoard.matches() ? "board:" + perBoard.group(1) : key;
	}

	/**
	 * Whether the account, as it is when the update runs, holds at most {@link #MAX_ENTRIES}
	 * choices once [set] is set and [unset] forgotten, or no more than it held: keys it already holds
	 * count once.
	 */
	private static AggregationExpression sizeAfter(List<String> set, List<String> unset) {
		Document held = new Document("$map", new Document("input",
				new Document("$objectToArray", new Document("$ifNull", List.of("$" + FIELD, new Document()))))
				.append("in", "$$this.k"));
		Document after = new Document("$setDifference", List.of(
				new Document("$setUnion", List.of(held, new Document("$literal", set))),
				new Document("$literal", unset)));
		return context -> new Document("$lte", List.of(new Document("$size", after),
				new Document("$max", List.of(MAX_ENTRIES, new Document("$size", held)))));
	}

	static boolean validKey(String key) {
		return key != null && key.length() <= MAX_KEY_LENGTH && KEY.matcher(key).matches();
	}

	static boolean validValue(String value) {
		return value.length() <= MAX_VALUE_LENGTH && VALUE.matcher(value).matches();
	}
}
