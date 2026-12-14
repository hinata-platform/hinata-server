package com.ahmadre.hinata.issue;

import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * How the issue list may be ordered (HP-66): by any column it shows, either way.
 *
 * <p>A token is a column with an optional direction, {@code priority_asc} or {@code due_desc}; the
 * historical {@code created}, {@code created_asc}, {@code updated} and {@code updated_asc} keep
 * their meaning. Only the columns named here are sortable, so a token never becomes a field path.
 *
 * <p>Created and updated sort on the stored instant, which an index serves. Every other column is
 * ordered in an aggregation, because what the list shows is not what is stored: a priority is a
 * rank, a person a name, a key a project key and a number. Ascending is the order the app lists
 * the values in (showstopper first, epic first, A to Z, earliest first), and an empty value comes
 * last whichever way the list runs, so a column of due dates opens on the next one due rather
 * than on every issue that has none.
 */
public final class IssueListSort {

	/** Rank of each priority, most pressing first, as the app lists them. */
	private static final List<String> PRIORITIES =
			List.of("SHOWSTOPPER", "CRITICAL", "MAJOR", "NORMAL", "MINOR", "TRIVIAL");

	/** Rank of each type, as the app lists them. */
	private static final List<String> TYPES = List.of("EPIC", "STORY", "TASK", "BUG", "FEATURE", "SUBTASK");

	/** The temporary fields a computed order adds and removes again. */
	private static final String KEY = "_sortKey";
	private static final String NEXT = "_sortNext";
	private static final String EMPTY = "_sortEmpty";
	private static final String JOINED = "_sortJoined";

	/** A sortable column. */
	public enum Column {
		KEY("key"), TITLE("title"), TYPE("type"), PRIORITY("priority"), STATE("state"),
		ASSIGNEE("assignee"), REPORTER("reporter"), PROJECT("project"), SPRINT("sprint"),
		START("start"), DUE("due"), POINTS("points"), ESTIMATE("estimate"), SPENT("spent"),
		RESOLVED("resolved"), CREATED("created"), UPDATED("updated");

		private final String token;

		Column(String token) {
			this.token = token;
		}

		public String token() {
			return token;
		}

		static Optional<Column> of(String token) {
			for (Column column : values()) {
				if (column.token.equals(token)) return Optional.of(column);
			}
			return Optional.empty();
		}
	}

	/** A column and a direction. */
	public record Order(Column column, boolean ascending) {

		/** Sorted on a stored, indexed instant: a plain find serves it. */
		public boolean indexed() {
			return column == Column.CREATED || column == Column.UPDATED;
		}
	}

	private IssueListSort() {
	}

	/** The order a token names; blank or unknown is the historical newest-modified-first. */
	public static Order parse(String token) {
		String raw = token == null ? "" : token.trim().toLowerCase(Locale.ROOT);
		boolean ascending = false;
		String name = raw;
		if (raw.endsWith("_asc")) {
			ascending = true;
			name = raw.substring(0, raw.length() - 4);
		}
		else if (raw.endsWith("_desc")) {
			name = raw.substring(0, raw.length() - 5);
		}
		Optional<Column> column = Column.of(name);
		if (column.isEmpty()) return new Order(Column.UPDATED, false);
		// "created" and "updated" without a direction were newest first, and stay so.
		return new Order(column.get(), ascending);
	}

	/** The find sort for an {@link Order#indexed() indexed} order, with a stable tiebreaker. */
	public static Sort indexedSort(Order order) {
		String field = order.column() == Column.CREATED ? "createdAt" : "updatedAt";
		return Sort.by(order.ascending() ? Sort.Direction.ASC : Sort.Direction.DESC, field)
				.and(Sort.by(Sort.Direction.DESC, "_id"));
	}

	/**
	 * The stages that order a matched set of issues by a computed key: work out the key, sort
	 * empties last and by the key, and drop the helper fields again. Skip and limit follow.
	 */
	public static List<AggregationOperation> stages(Order order, Map<String, String> collections) {
		List<AggregationOperation> stages = new ArrayList<>();
		Join join = joinFor(order.column(), collections);
		if (join != null) stages.add(context -> join.lookup());
		Object key = keyOf(order.column());
		Document fields = new Document(KEY, key).append(EMPTY, emptyFlag(key));
		if (order.column() == Column.KEY) fields.append(NEXT, "$numberInProject");
		stages.add(context -> new Document("$addFields", fields));
		int direction = order.ascending() ? 1 : -1;
		Document sort = new Document(EMPTY, 1).append(KEY, direction);
		if (order.column() == Column.KEY) sort.append(NEXT, direction);
		sort.append("_id", -1);
		stages.add(context -> new Document("$sort", sort));
		return stages;
	}

	/** Removes what {@link #stages} added; goes after skip and limit. */
	public static AggregationOperation cleanup() {
		return context -> new Document("$unset", List.of(KEY, NEXT, EMPTY, JOINED));
	}

	/** Whether the column compares text, which the list wants without regard to case. */
	public static boolean comparesText(Order order) {
		return switch (order.column()) {
			case KEY, TITLE, STATE, ASSIGNEE, REPORTER, PROJECT, SPRINT -> true;
			default -> false;
		};
	}

	private static Object keyOf(Column column) {
		return switch (column) {
			// The project key; the number follows as the second key.
			case KEY -> new Document("$arrayElemAt",
					List.of(new Document("$split", List.of(new Document("$ifNull", List.of("$readableId", "")), "-")), 0));
			case TITLE -> "$title";
			case TYPE -> rank("$type", TYPES);
			case PRIORITY -> rank("$priority", PRIORITIES);
			case STATE -> "$state";
			case ASSIGNEE, REPORTER -> new Document("$ifNull", List.of(
					new Document("$arrayElemAt", List.of("$" + JOINED + ".displayName", 0)),
					new Document("$arrayElemAt", List.of("$" + JOINED + ".username", 0))));
			case PROJECT, SPRINT -> new Document("$arrayElemAt", List.of("$" + JOINED + ".name", 0));
			case START -> "$startDate";
			case DUE -> "$dueDate";
			case POINTS -> "$storyPoints";
			case ESTIMATE -> "$estimateMinutes";
			case SPENT -> "$spentMinutes";
			case RESOLVED -> "$resolvedAt";
			case CREATED -> "$createdAt";
			case UPDATED -> "$updatedAt";
		};
	}

	/** 1 for an issue without a value in the column, so it sorts after every issue with one. */
	private static Document emptyFlag(Object key) {
		Object value = new Document("$ifNull", Arrays.asList(key, null));
		return new Document("$cond", List.of(
				new Document("$in", List.of(value, Arrays.asList(null, ""))), 1, 0));
	}

	/** The position of a value in {@code order}; an unknown value has none and sorts last. */
	private static Document rank(String field, List<String> order) {
		List<Document> branches = new ArrayList<>();
		for (int i = 0; i < order.size(); i++) {
			branches.add(new Document("case", new Document("$eq", List.of(field, order.get(i)))).append("then", i));
		}
		return new Document("$switch", new Document("branches", branches).append("default", null));
	}

	private record Join(Document lookup) {
	}

	/** The document a column's name lives in: the person, the project or the sprint. */
	private static Join joinFor(Column column, Map<String, String> collections) {
		Object id = switch (column) {
			// The first assignee is the one the list shows.
			case ASSIGNEE -> new Document("$ifNull", List.of(
					new Document("$arrayElemAt", List.of("$assigneeIds", 0)), "$assigneeId"));
			case REPORTER -> "$reporterId";
			case PROJECT -> "$projectId";
			case SPRINT -> "$sprintId";
			default -> null;
		};
		if (id == null) return null;
		String from = switch (column) {
			case ASSIGNEE, REPORTER -> collections.get("users");
			case PROJECT -> collections.get("projects");
			default -> collections.get("sprints");
		};
		Document project = switch (column) {
			case ASSIGNEE, REPORTER -> new Document("displayName", 1).append("username", 1);
			default -> new Document("name", 1);
		};
		// Ids are kept as strings on the issue and as object ids on their own documents.
		Document asObjectId = new Document("$convert", new Document("input", "$$ref")
				.append("to", "objectId").append("onError", null).append("onNull", null));
		Document lookup = new Document("$lookup", new Document("from", from)
				.append("let", new Document("ref", id))
				.append("pipeline", List.of(
						new Document("$match", new Document("$expr", new Document("$eq", List.of("$_id", asObjectId)))),
						new Document("$project", project)))
				.append("as", JOINED));
		return new Join(lookup);
	}
}
