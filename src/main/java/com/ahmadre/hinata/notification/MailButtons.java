package com.ahmadre.hinata.notification;

import java.util.HashMap;
import java.util.Map;

/**
 * The caption of a mail's button, worked out from where the button leads.
 *
 * <p>The button opens the in-app route the notice links to, so the route is what the caption has
 * to name: "Open issue" only on an issue, "View sessions" on the list of sessions, and so on. The
 * notification type is the wrong key for this, because one type links to different places (an
 * assignment to one issue or to the list of several, a budget alert to the project's settings or
 * to a sprint's board, a correction request to the approvals, the invoices or the corrections). A
 * route nobody named here gets the neutral "Open in Hinata", so a new kind of mail can never claim
 * to open something it does not.
 *
 * <p>Takes the relative route a notification stores (e.g. {@code /issues/ACME-42?comment=c1}),
 * never the relayed absolute link the mail carries.
 */
public final class MailButtons {

	/** The neutral caption for a route without a caption of its own. */
	public static final String FALLBACK = "notify.cta.open";

	private MailButtons() {
	}

	/** The message key of the caption for a button leading to [link]. */
	public static String labelKey(String link) {
		if (link == null || link.isBlank() || !link.startsWith("/")) {
			return FALLBACK;
		}
		int query = link.indexOf('?');
		String path = query < 0 ? link : link.substring(0, query);
		Map<String, String> params = query < 0 ? Map.of() : params(link.substring(query + 1));
		String[] segments = path.substring(1).split("/");
		String first = segments[0];
		String second = segments.length > 1 ? segments[1] : "";
		return switch (first) {
			case "issues" -> second.isEmpty() ? "notify.cta.openIssues" : "notify.cta.openIssue";
			case "watched" -> "notify.cta.openIssues";
			case "board", "boards" -> "notify.cta.openBoard";
			case "projects" -> segments.length > 2 && "settings".equals(segments[2])
					&& "timeTracking".equals(params.get("section")) ? "notify.cta.openBudget" : "notify.cta.openProject";
			case "teams" -> "notify.cta.openTeam";
			case "settings" -> switch (params.getOrDefault("section", "")) {
				case "sessions" -> "notify.cta.viewSessions";
				case "security" -> "notify.cta.openSecurity";
				case "notifications" -> "notify.cta.openNotificationSettings";
				default -> "notify.cta.openSettings";
			};
			case "timesheet" -> "notify.cta.openTimesheet";
			case "time" -> time(second, params);
			case "organization" -> "corrections".equals(params.get("section"))
					? "notify.cta.openCorrections" : "notify.cta.openOrganization";
			case "shifts" -> !"events".equals(second) ? "notify.cta.openShifts"
					: params.containsKey("shift") ? "notify.cta.openShift" : "notify.cta.openShiftEvent";
			case "moderation" -> "cases".equals(second) ? "notify.cta.openCase" : "notify.cta.openModeration";
			case "admin" -> "moderation".equals(params.get("section")) ? "notify.cta.openModeration" : FALLBACK;
			case "notices" -> "moderation.notice.open";
			default -> FALLBACK;
		};
	}

	private static String time(String area, Map<String, String> params) {
		return switch (area) {
			case "timesheet" -> "notify.cta.openTimesheet";
			case "approvals" -> "notify.cta.openApprovals";
			case "absences" -> params.containsKey("request") ? "notify.cta.openRequest" : "notify.cta.openAbsences";
			case "shared" -> "notify.cta.openSharedTime";
			case "reports" -> "notify.cta.openReport";
			case "calendar" -> "notify.cta.openCalendar";
			case "invoices" -> "notify.cta.openInvoices";
			default -> "notify.cta.openTime";
		};
	}

	private static Map<String, String> params(String query) {
		Map<String, String> params = new HashMap<>();
		for (String pair : query.split("&")) {
			int equals = pair.indexOf('=');
			if (equals > 0) {
				params.putIfAbsent(pair.substring(0, equals), pair.substring(equals + 1));
			}
			else if (!pair.isEmpty()) {
				params.putIfAbsent(pair, "");
			}
		}
		return params;
	}
}
