package com.ahmadre.hinata.notification;

import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.weeklysummary.WeeklySummaryService;
import com.ahmadre.hinata.weeklysummary.WeeklySummaryService.WeeklySummary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Weekly workspace digest: every Monday morning each active user gets their
 * Weekly Summary — the team's work over the past week and their own upcoming
 * to-dos — as an in-app notice (linking to the in-app summary page) and a rich
 * templated e-mail. Delivery is gated by the recipient's {@code digest} channel
 * preference (default: e-mail on, push off). Users with nothing to report are
 * skipped so the digest never becomes noise. The aggregation is shared with the
 * in-app {@code GET /api/v1/weekly-summary} so the page and the mail never diverge.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WeeklyDigestJob {

	/** Contributors / to-dos surfaced inline in the e-mail (the page shows more). */
	private static final int MAIL_CONTRIBUTORS = 5;

	private final UserRepository users;
	private final WeeklySummaryService weeklySummary;
	private final NotificationService notificationService;
	private final com.ahmadre.hinata.common.UserWords words;
	private final GatewayService gateway;

	@Scheduled(cron = "0 0 7 * * MON")
	public void send() {
		int sent = 0;
		for (User user : users.findByActiveIsTrue()) {
			WeeklySummary summary = weeklySummary.forUser(user);
			if (summary.isEmpty()) {
				continue; // nothing worth a digest this week
			}
			String title = words.of(user, "notify.weekly.title");
			String body = summaryBody(user, summary);
			notificationService.notifyWeeklySummary(user, title, body, mailModel(user, summary));
			sent++;
		}
		if (sent > 0) {
			log.info("Sent weekly summary to {} user(s)", sent);
		}
	}

	/** One-line teaser for the in-app (bell) notice and the push. */
	private String summaryBody(User user, WeeklySummary s) {
		long done = s.team().completed();
		long todo = s.upcoming().total();
		long overdue = s.upcoming().overdue();
		return overdue > 0
				? words.of(user, "notify.weekly.bodyOverdue", done, todo, overdue)
				: words.of(user, "notify.weekly.body", done, todo);
	}

	/** Flat model for {@code email/weekly-summary.html} (Thymeleaf reads map keys). */
	private Map<String, Object> mailModel(User user, WeeklySummary s) {
		Locale locale = words.localeOf(user);
		DateTimeFormatter dayFmt = DateTimeFormatter.ofPattern("MMM d", locale);

		Map<String, Object> model = new HashMap<>();
		model.put("locale", locale.getLanguage());
		model.put("displayName", user.getDisplayName());
		model.put("weekRange", s.weekStart().format(dayFmt) + " – " + s.weekEnd().format(dayFmt));
		model.put("completed", s.team().completed());
		model.put("created", s.team().created());
		model.put("focusLabel", focusLabel(s.team().focusMinutes()));
		model.put("summaryLink", link("/weekly-summary"));
		model.put("focusLink", link("/time"));
		model.put("moreLink", link("/weekly-summary"));

		List<Map<String, Object>> contributors = new ArrayList<>();
		s.team().contributors().stream().limit(MAIL_CONTRIBUTORS).forEach(c -> {
			Map<String, Object> m = new HashMap<>();
			m.put("displayName", c.displayName());
			m.put("initials", initials(c.displayName()));
			m.put("completed", c.completed());
			m.put("link", c.userId() != null ? link("/people/" + c.userId()) : null);
			contributors.add(m);
		});
		model.put("contributors", contributors);

		List<Map<String, Object>> highlights = new ArrayList<>();
		for (Issue h : s.team().highlights()) {
			Map<String, Object> m = new HashMap<>();
			m.put("readableId", h.getReadableId());
			m.put("title", h.getTitle());
			m.put("link", link("/issues/" + h.getReadableId()));
			highlights.add(m);
		}
		model.put("highlights", highlights);

		if (s.team().sprint() != null) {
			var sp = s.team().sprint();
			Map<String, Object> m = new HashMap<>();
			m.put("name", sp.name());
			m.put("day", sp.day());
			m.put("days", sp.days());
			m.put("issuesDone", sp.issuesDone());
			m.put("issuesTotal", sp.issuesTotal());
			m.put("link", sp.boardId() != null ? link("/board/" + sp.boardId()) : link("/weekly-summary"));
			model.put("sprint", m);
		} else {
			model.put("sprint", null);
		}

		LocalDate today = s.weekEnd();
		List<Map<String, Object>> upcoming = new ArrayList<>();
		for (Issue t : s.upcoming().items()) {
			boolean overdue = t.getDueDate() != null && t.getDueDate().isBefore(today);
			Map<String, Object> m = new HashMap<>();
			m.put("readableId", t.getReadableId());
			m.put("title", t.getTitle());
			m.put("link", link("/issues/" + t.getReadableId()));
			m.put("due", t.getDueDate() != null ? t.getDueDate().format(dayFmt) : null);
			m.put("overdue", overdue);
			upcoming.add(m);
		}
		model.put("upcoming", upcoming);
		model.put("upcomingTotal", s.upcoming().total());
		model.put("upcomingShown", s.upcoming().items().size());
		model.put("overdueCount", s.upcoming().overdue());
		return model;
	}

	/**
	 * A signed link into the app for one entry of the mail, the same kind the
	 * button gets: every tile, row and card opens what it shows.
	 */
	private String link(String path) {
		return gateway.relayLink(path, null);
	}

	/** "3h 20m" / "45m" / "0m" from a minute count. */
	private static String focusLabel(int minutes) {
		if (minutes <= 0) {
			return "0m";
		}
		int h = minutes / 60;
		int m = minutes % 60;
		if (h == 0) {
			return m + "m";
		}
		return m == 0 ? h + "h" : h + "h " + m + "m";
	}

	/** Up to two initials from a display name, for the avatar chip. */
	private static String initials(String name) {
		if (name == null || name.isBlank()) {
			return "?";
		}
		String[] parts = name.trim().split("\\s+");
		String first = parts[0].substring(0, 1);
		String second = parts.length > 1 ? parts[parts.length - 1].substring(0, 1) : "";
		return (first + second).toUpperCase(Locale.ROOT);
	}
}
