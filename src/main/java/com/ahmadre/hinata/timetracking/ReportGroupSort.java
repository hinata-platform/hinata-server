package com.ahmadre.hinata.timetracking;

import java.util.Locale;

/**
 * How the groups of a summary may be ordered (HP-66): by their name or bucket, or by one of their
 * figures, either way. A token is {@code label}, {@code total}, {@code billable} or
 * {@code entries} with an optional {@code _asc} or {@code _desc}; blank or unknown keeps the
 * report's own order (buckets by date, everything else by size, people by name).
 *
 * <p>People are only ever ordered by name. A list of colleagues ranked by the hours they booked is
 * a ranking nobody asked for (R10), so a figure token on a grouping by person is ignored.
 */
record ReportGroupSort(Column column, boolean ascending) {

	enum Column {
		LABEL, TOTAL, BILLABLE, ENTRIES
	}

	/** The order [token] names for [groupBy], or null for the report's own order. */
	static ReportGroupSort parse(String token, TimeReportService.GroupBy groupBy) {
		if (token == null || token.isBlank()) return null;
		String raw = token.trim().toLowerCase(Locale.ROOT);
		boolean ascending = true;
		String name = raw;
		if (raw.endsWith("_asc")) {
			name = raw.substring(0, raw.length() - 4);
		}
		else if (raw.endsWith("_desc")) {
			ascending = false;
			name = raw.substring(0, raw.length() - 5);
		}
		Column column = switch (name) {
			case "label" -> Column.LABEL;
			case "total" -> Column.TOTAL;
			case "billable" -> Column.BILLABLE;
			case "entries" -> Column.ENTRIES;
			default -> null;
		};
		if (column == null) return null;
		if (groupBy == TimeReportService.GroupBy.USER && column != Column.LABEL) return null;
		return new ReportGroupSort(column, ascending);
	}

	/** The field of a grouped row a figure is summed into. */
	String figureField() {
		return switch (column) {
			case TOTAL -> "minutes";
			case BILLABLE -> "billable";
			case ENTRIES -> "entries";
			case LABEL -> throw new IllegalStateException("a label is no figure");
		};
	}
}
