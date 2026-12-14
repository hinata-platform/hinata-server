package com.ahmadre.hinata.me;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.ArrayOperators.Size;
import org.springframework.data.mongodb.core.aggregation.ComparisonOperators;
import org.springframework.data.mongodb.core.aggregation.ConditionalOperators;
import org.springframework.data.mongodb.core.aggregation.ObjectOperators;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.util.Map;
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
	 *                      {@code error.viewPreferences.tooMany} when new keys would pass
	 *                      {@link #MAX_ENTRIES}
	 */
	public Map<String, String> apply(User user, Map<String, String> changes) {
		if (changes == null || changes.isEmpty() || changes.size() > MAX_CHANGES) {
			throw ApiException.badRequest("error.viewPreferences.invalid");
		}
		Update update = new Update();
		Map<String, String> held = user.getViewPreferences();
		int added = 0;
		for (Map.Entry<String, String> change : changes.entrySet()) {
			String key = change.getKey();
			String value = change.getValue();
			if (!validKey(key) || (value != null && !validValue(value))) {
				throw ApiException.badRequest("error.viewPreferences.invalid");
			}
			if (value == null) {
				update.unset(FIELD + "." + key);
			} else {
				update.set(FIELD + "." + key, value);
				if (!held.containsKey(key)) added++;
			}
		}
		if (added > 0 && held.size() + added > MAX_ENTRIES) {
			throw ApiException.conflict("error.viewPreferences.tooMany", MAX_ENTRIES);
		}
		Criteria mine = Criteria.where("_id").is(user.getId());
		if (added > 0) {
			// The bound is checked again by the update itself, against the document as it is
			// then: requests racing past the check above can add at most one request's keys.
			mine = mine.andOperator(Criteria.expr(ComparisonOperators.Lte.valueOf(
					Size.lengthOfArray(ObjectOperators.ObjectToArray.valueOfToArray(
							ConditionalOperators.ifNull(FIELD).then(new Document()))))
					.lessThanEqualToValue(MAX_ENTRIES - added)));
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

	static boolean validKey(String key) {
		return key != null && key.length() <= MAX_KEY_LENGTH && KEY.matcher(key).matches();
	}

	static boolean validValue(String value) {
		return value.length() <= MAX_VALUE_LENGTH && VALUE.matcher(value).matches();
	}
}
