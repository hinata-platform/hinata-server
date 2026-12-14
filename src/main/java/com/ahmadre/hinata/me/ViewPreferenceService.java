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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
 * <p>A board's choices are keyed by its id ({@code board:<id>:…}), so they go with the board: the
 * deletion of a board forgets them on every account ({@link #forgetBoards}). Without that, boards
 * long gone would fill the bound below.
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
	 * {@code _}, starting with a lower-case letter, such as {@code board:6b1d…:grouping}.
	 */
	static final Pattern KEY = Pattern.compile("[a-z][A-Za-z0-9]*(?:[:_-][A-Za-z0-9]+)*");

	static final int MAX_KEY_LENGTH = 96;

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
		Update update = new Update();
		List<String> setKeys = new ArrayList<>();
		List<String> unsetKeys = new ArrayList<>();
		for (Map.Entry<String, String> change : changes.entrySet()) {
			String key = change.getKey();
			String value = change.getValue();
			if (!validKey(key) || (value != null && !validValue(value))) {
				throw ApiException.badRequest("error.viewPreferences.invalid");
			}
			if (value == null) {
				update.unset(FIELD + "." + key);
				unsetKeys.add(key);
			} else {
				update.set(FIELD + "." + key, value);
				setKeys.add(key);
			}
		}
		Set<String> heldAfter = new HashSet<>(user.getViewPreferences().keySet());
		heldAfter.addAll(setKeys);
		unsetKeys.forEach(heldAfter::remove);
		if (heldAfter.size() > MAX_ENTRIES) {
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
		return after;
	}

	/**
	 * Forgets the choices every account made on the boards [boardIds], which are gone. One update
	 * over the accounts, writing only those that held such a choice.
	 */
	public void forgetBoards(Collection<String> boardIds) {
		List<Document> outside = boardIds.stream()
				.map(id -> new Document("$ne", List.of(new Document("$indexOfCP", List.of("$$this.k", new Document("$literal", boardPrefix(id)))), 0)))
				.toList();
		if (outside.isEmpty()) return;
		Document entries = new Document("$objectToArray", new Document("$ifNull", List.of("$" + FIELD, new Document())));
		Document kept = new Document("$filter", new Document("input", entries).append("cond", new Document("$and", outside)));
		Document holdsOne = new Document("$expr",
				new Document("$lt", List.of(new Document("$size", kept), new Document("$size", entries))));
		mongo.getCollection(mongo.getCollectionName(User.class)).updateMany(holdsOne,
				List.of(new Document("$set", new Document(FIELD, new Document("$arrayToObject", kept)))));
	}

	/** What every key of a board's choices starts with. */
	public static String boardPrefix(String boardId) {
		return "board:" + boardId + ":";
	}

	/**
	 * Whether the account, as it is when the update runs, holds at most {@link #MAX_ENTRIES}
	 * choices once [set] is set and [unset] forgotten: keys it already holds count once.
	 */
	private static AggregationExpression sizeAfter(List<String> set, List<String> unset) {
		Document held = new Document("$map", new Document("input",
				new Document("$objectToArray", new Document("$ifNull", List.of("$" + FIELD, new Document()))))
				.append("in", "$$this.k"));
		Document after = new Document("$setDifference", List.of(
				new Document("$setUnion", List.of(held, new Document("$literal", set))),
				new Document("$literal", unset)));
		return context -> new Document("$lte", List.of(new Document("$size", after), MAX_ENTRIES));
	}

	static boolean validKey(String key) {
		return key != null && key.length() <= MAX_KEY_LENGTH && KEY.matcher(key).matches();
	}

	static boolean validValue(String value) {
		return value.length() <= MAX_VALUE_LENGTH && VALUE.matcher(value).matches();
	}
}
