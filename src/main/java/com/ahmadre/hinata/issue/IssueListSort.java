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
 * rank, a status a place in the workflow, a person a name, a key a project key and a number.
 * Ascending is the order the app lists the values in (showstopper first, epic first, the first
 * workflow state first, A to Z, earliest first), and an empty value comes last whichever way the
 * list runs, so a column of due dates opens on the next one due rather than on every issue that
 * has none.
 *
 * <p>The aggregation carries only the fields the order needs and hands back ids, so it sorts small
 * documents; the page's issues are read by id afterwards. Text compares in lower case rather than
 * under a collation, because a collation would also apply to the match and keep it off the issue
 * indexes. The name of a project or sprint only orders an issue whose project the reader is in:
 * an issue merely shared with them shows neither, so neither may place it.
 */
public final class IssueListSort {

	/**
	 * Rank of each priority, most pressing first, as the app lists them; the names of older data
	 * sit at the severity they meant.
	 */
	private static final List<String> PRIORITIES = List.of(
			"SHOWSTOPPER", "CRITICAL", "URGENT", "MAJOR", "HIGH", "NORMAL", "MINOR", "LOW", "TRIVIAL");

	/** Rank of each type, as the app lists them. */
	private static final List<String> TYPES = List.of("EPIC", "STORY", "TASK", "BUG", "FEATURE", "SUBTASK");

	/** The temporary fields a computed order adds and removes again. */
	private static final String KEY = "_sortKey";
	private static final String NEXT = "_sortNext";
	private static final String EMPTY = "_sortEmpty";
	private static final String JOINED = "_sortJoined";
	private static final String REF = "_sortRef";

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
	 * What a computed order needs to know beyond the issues: where names live, which projects the
	 * reader is in, and the workflow states of those projects in the order they define them.
	 *
	 * @param collections the collections of {@code users}, {@code projects} and {@code sprints}
	 * @param readable    the projects whose issues the reader reads in full
	 * @param states      the workflow states, upper case, in the order the projects list them
	 */
	public record Context(Map<String, String> collections, List<String> readable, List<String> states) {
	}

	/**
	 * The stages that order a matched set of issues by a computed key: keep the fields the key
	 * needs, work it out, and sort empties last and by the key. Skip, limit and {@link #idsOnly()}
	 * follow.
	 */
	public static List<AggregationOperation> stages(Order order, Context context) {
		List<AggregationOperation> stages = new ArrayList<>();
		Document keep = new Document("projectId", 1);
		for (String field : fieldsOf(order.column())) keep.append(field, 1);
		stages.add(ctx -> new Document("$project", keep));
		Join join = joinFor(order.column(), context.collections());
		if (join != null) {
			stages.add(ctx -> new Document("$addFields", new Document(REF, join.ref())));
			stages.add(ctx -> join.lookup());
		}
		Object key = keyOf(order.column(), context);
		Document fields = new Document(KEY, key).append(EMPTY, emptyFlag(emptyOf(order.column(), key)));
		Object next = nextOf(order.column());
		if (next != null) fields.append(NEXT, next);
		stages.add(ctx -> new Document("$addFields", fields));
		int direction = order.ascending() ? 1 : -1;
		Document sort = new Document(EMPTY, 1).append(KEY, direction);
		if (next != null) sort.append(NEXT, direction);
		sort.append("_id", -1);
		stages.add(ctx -> new Document("$sort", sort));
		return stages;
	}

	/** Keeps only the ids of the sorted page; goes after skip and limit. */
	public static AggregationOperation idsOnly() {
		return ctx -> new Document("$project", new Document("_id", 1));
	}

	/** The stored fields a column's key is worked out from, besides the project. */
	private static List<String> fieldsOf(Column column) {
		return switch (column) {
			case KEY -> List.of("readableId", "numberInProject");
			case TITLE -> List.of("title");
			case TYPE -> List.of("type");
			case PRIORITY -> List.of("priority");
			case STATE -> List.of("state");
			case ASSIGNEE -> List.of("assigneeIds", "assigneeId");
			case REPORTER -> List.of("reporterId");
			case PROJECT -> List.of();
			case SPRINT -> List.of("sprintId");
			case START -> List.of("startDate");
			case DUE -> List.of("dueDate");
			case POINTS -> List.of("storyPoints");
			case ESTIMATE -> List.of("estimateMinutes");
			case SPENT -> List.of("spentMinutes");
			case RESOLVED -> List.of("resolvedAt");
			case CREATED -> List.of("createdAt");
			case UPDATED -> List.of("updatedAt");
		};
	}

	/** The second key, where the first one ties by design. */
	private static Object nextOf(Column column) {
		return switch (column) {
			case KEY -> "$numberInProject";
			// A state no project of the reader defines ranks after the known ones, by name.
			case STATE -> lower("$state");
			default -> null;
		};
	}

	/** What decides whether the column is empty, where that is not the key itself. */
	private static Object emptyOf(Column column, Object key) {
		return column == Column.STATE ? "$state" : key;
	}

	private static Document lower(Object value) {
		return new Document("$toLower", value);
	}

	private static Object keyOf(Column column, Context context) {
		return switch (column) {
			// The project key; the number follows as the second key.
			case KEY -> lower(new Document("$arrayElemAt",
					List.of(new Document("$split", List.of(new Document("$ifNull", List.of("$readableId", "")), "-")), 0)));
			case TITLE -> lower("$title");
			case TYPE -> rank("$type", TYPES);
			case PRIORITY -> rank("$priority", PRIORITIES);
			case STATE -> stateRank(context.states());
			case ASSIGNEE, REPORTER -> lower(new Document("$ifNull", List.of(
					new Document("$arrayElemAt", List.of("$" + JOINED + ".displayName", 0)),
					new Document("$arrayElemAt", List.of("$" + JOINED + ".username", 0)))));
			case PROJECT, SPRINT -> new Document("$cond", Arrays.asList(
					new Document("$in", List.of("$projectId", context.readable())),
					lower(new Document("$arrayElemAt", List.of("$" + JOINED + ".name", 0))),
					null));
			case START -> "$startDate";
			case DUE -> "$dueDate";
			case POINTS -> "$storyPoints";
			case ESTIMATE -> "$estimateMinutes";
			// Nothing logged reads as empty in the list, not as zero.
			case SPENT -> new Document("$cond", Arrays.asList(
					new Document("$gt", List.of("$spentMinutes", 0)), "$spentMinutes", null));
			case RESOLVED -> "$resolvedAt";
			case CREATED -> "$createdAt";
			case UPDATED -> "$updatedAt";
		};
	}

	/** The place of the issue's state in the workflow; one the reader's projects lack goes last. */
	private static Document stateRank(List<String> states) {
		Document at = new Document("$indexOfArray", List.of(states,
				new Document("$toUpper", new Document("$ifNull", List.of("$state", "")))));
		return new Document("$let", new Document("vars", new Document("at", at))
				.append("in", new Document("$cond", List.of(
						new Document("$lt", List.of("$$at", 0)), states.size(), "$$at"))));
	}

	/** 1 for an issue without a value in the column, so it sorts after every issue with one. */
	private static Document emptyFlag(Object key) {
		Object value = new Document("$ifNull", Arrays.asList(key, null));
		return new Document("$cond", List.of(
				new Document("$in", List.of(value, Arrays.asList(null, ""))), 1, 0));
	}

	/** The position of a value in {@code order}, in any case; an unknown value has none and sorts last. */
	private static Document rank(String field, List<String> order) {
		Document upper = new Document("$toUpper", new Document("$ifNull", List.of(field, "")));
		List<Document> branches = new ArrayList<>();
		for (int i = 0; i < order.size(); i++) {
			branches.add(new Document("case", new Document("$eq", List.of(upper, order.get(i)))).append("then", i));
		}
		return new Document("$switch", new Document("branches", branches).append("default", null));
	}

	private record Join(Object ref, Document lookup) {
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
		// Ids are kept as strings on the issue and as object ids on their own documents; joined on
		// the converted id, the lookup reads the other collection's _id index once per issue.
		Document asObjectId = new Document("$convert", new Document("input", id)
				.append("to", "objectId").append("onError", null).append("onNull", null));
		Document lookup = new Document("$lookup", new Document("from", from)
				.append("localField", REF)
				.append("foreignField", "_id")
				.append("pipeline", List.of(new Document("$project", project)))
				.append("as", JOINED));
		return new Join(asObjectId, lookup);
	}
}
