package com.ahmadre.hinata.notification;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the transactional e-mail templates against the failures that are
 * invisible until a real mail lands in someone's inbox: a template that no
 * longer parses, a message key that was renamed on one side of the bundle, a
 * locale that silently falls back to English, or a CTA that renders without its
 * link. Runs on the same Spring/SpEL Thymeleaf engine the application uses.
 */
class EmailTemplateRenderTest {

	private final SpringTemplateEngine engine = EmailFixtures.engine();

	/**
	 * Rendering is the only thing exercised here, and it touches none of the
	 * collaborators — going through the real service means the Locale derivation
	 * and the masthead injection are under test instead of re-implemented.
	 */
	private final MailService mail =
			new MailService(null, null, null, EmailFixtures.settings(), EmailFixtures.brandLogo(), null);

	static List<String> templates() {
		return EmailFixtures.TEMPLATES;
	}

	@ParameterizedTest(name = "{0} renders in both locales")
	@MethodSource("templates")
	void rendersInBothLocales(String template) {
		for (String locale : List.of("de", "en")) {
			String html = render(template, locale);

			assertThat(html)
					.as("%s (%s) must be a complete document", template, locale)
					.startsWith("<!DOCTYPE html>")
					.contains("<html")
					.contains("</html>");
			assertThat(html)
					.as("%s (%s) must carry the brand chrome", template, locale)
					.contains("Hinata")
					.contains("cid:") // the inlined masthead is referenced by Content-ID
					.doesNotContain("hn-canvas\" style=\"background:#F2F1F8"); // the retired palette
			assertThat(html)
					.as("%s (%s) must not leak an unresolved message key", template, locale)
					.doesNotContain("??email.")
					.doesNotContain("email.eyebrow.");
			assertThat(html)
					.as("%s (%s) must not leak an unrendered expression", template, locale)
					// Leading space on purpose: `width:`/`max-width:` end in "th:".
					.doesNotContain(" th:")
					.doesNotContain("data-th-")
					.doesNotContain("xmlns:th")
					.doesNotContain("${");
		}
	}

	/**
	 * The whole point of the message bundle: a German recipient gets German. A
	 * missing {@code _de} key, a wrong Context locale or
	 * {@code fallback-to-system-locale} creeping back on would all show up here.
	 */
	@Test
	void germanRecipientsGetGermanCopy() {
		assertThat(render("email/password-reset", "de"))
				.contains("Passwort zurücksetzen")
				.contains("Diese Nachricht wurde automatisch");
		assertThat(render("email/password-reset", "en"))
				.contains("Reset your password")
				.contains("This is an automated message")
				.doesNotContain("Passwort");
	}

	/** Arguments must reach MessageFormat rather than printing as {0}. */
	@Test
	void interpolatesMessageArguments() {
		assertThat(render("email/verify-email", "de"))
				.contains("Ada Lovelace")
				.contains("24 Stunden gültig")
				.doesNotContain("{0}");
		assertThat(render("email/invite", "en"))
				.contains("Jördis Brandt has invited you")
				.contains("valid for 7 days");
	}

	/** The eyebrow key is resolved through preprocessing, not printed raw. */
	@Test
	void notificationShowsItsTypeLabel() {
		assertThat(render("email/notification", "de")).contains("Dir zugewiesen");
		assertThat(render("email/notification", "en")).contains("Assigned to you");
		assertThat(render("email/notification#update", "de")).contains("Vorgang aktualisiert");
	}

	/**
	 * The change mail leads to its issue and says so; a notification sent without a
	 * caption falls back to the neutral one, never to "Open issue".
	 */
	@Test
	void theButtonSaysWhatItOpens() {
		assertThat(render("email/issue-changes", "de")).contains("Vorgang öffnen");
		assertThat(render("email/issue-changes", "en")).contains("Open issue");
		for (String locale : List.of("de", "en")) {
			java.util.Map<String, Object> model = EmailFixtures.model("email/notification", locale);
			model.remove("ctaLabel");
			String html = mail.render(engine, EmailFixtures.templateOf("email/notification"), model);
			assertThat(html).as(locale).contains("de".equals(locale) ? "In Hinata öffnen" : "Open in Hinata")
					.doesNotContain("Vorgang öffnen").doesNotContain("Open issue");
		}
	}

	/**
	 * Both change mails paint the same diff: the state before struck through in
	 * red, the state after in green. Asserted on the mark-up rather than on the
	 * words, because the words are the sample's and the mark-up is the promise —
	 * a client that drops the colours still has the strikethrough, and a reader
	 * still has both halves.
	 */
	@Test
	void bothChangeMailsPaintTheDiff() {
		for (String template : List.of("email/issue-changes", "email/notification#update")) {
			assertThat(render(template, "de"))
					.as(template)
					// The classes, not the shades: they are what the dark-mode block keys
					// off, and a palette tweak is not a broken promise.
					.contains("class=\"hn-danger\"")
					.contains("class=\"hn-now\"")
					.contains("text-decoration:line-through")
					.contains("&#8594;")
					// The state before and the state after, both in full: the defect this
					// replaced showed only what left.
					.contains("Jördis Brandt, Ada Lovelace")
					.contains("Ada Lovelace, Marek Wilczyński")
					// A description edit shows the words that moved, never the bare word.
					.doesNotContain(">geändert<");
		}
	}

	/** The notification template serves every other notice too, and those have no
	 *  diff — the change section must simply not appear. */
	@Test
	void aNotificationWithoutChangesHasNoChangeSection() {
		assertThat(render("email/notification", "de"))
				.doesNotContain("class=\"hn-now\"")
				.doesNotContain("ÄNDERUNGEN")
				.doesNotContain("Änderungen");
	}

	/** Every CTA must carry a real href, and the copy-paste fallback with it. */
	@Test
	void ctaLinksAreRendered() {
		String html = render("email/password-reset", "de");
		assertThat(html)
				.contains("href=\"https://track.asta.hn/reset-password?token=")
				.contains("Button funktioniert nicht?");
	}

	/**
	 * Mails whose action link is absent (deactivated, deleted) must render the
	 * body without an empty button — {@code th:if} on the fragment call, not a
	 * button pointing at nothing.
	 */
	@Test
	void omitsTheButtonWhenThereIsNoLink() {
		assertThat(render("email/account-deactivated", "de"))
				.doesNotContain("border-radius:999px;background:#2D2B55");
		assertThat(render("email/account-activated", "de"))
				.contains("border-radius:999px;background:#2D2B55");
	}

	/** The digest is the only mail with lists; empty ones must not blow up. */
	@Test
	void weeklySummaryRendersItsSections() {
		String html = render("email/weekly-summary", "de");
		assertThat(html)
				.contains("Aktiver Sprint")
				.contains("Top-Mitwirkende")
				.contains("Marek Wilczyński")
				.contains("HIN-142")
				.contains("1 überfällig");
	}

	/** Every tile, row and card of the digest opens what it shows. */
	@Test
	void weeklySummaryLinksEveryEntry() {
		String html = render("email/weekly-summary", "de");
		String base = "https://track.asta.hn";
		assertThat(html)
				// highlights and the week ahead: one link per issue (two for a dated to-do)
				.contains("href=\"" + base + "/issues/HIN-131\"")
				.contains("href=\"" + base + "/issues/HIN-127\"")
				.contains("href=\"" + base + "/issues/HIN-119\"")
				.contains("href=\"" + base + "/issues/HIN-151\"")
				// sprint card, contributors, tiles and the "more" line
				.contains("href=\"" + base + "/board/b12\"")
				.contains("href=\"" + base + "/people/mw\"")
				.contains("href=\"" + base + "/time\"");
		assertThat(countOf(html, "href=\"" + base + "/issues/HIN-142\"")).isEqualTo(2);
		// two tiles, the "more" line and the button
		assertThat(countOf(html, "href=\"" + base + "/weekly-summary\"")).isEqualTo(4);
	}

	/** On a phone the figure tiles stay in one row; the breakpoint only tightens them. */
	@Test
	void figureTilesStayInOneRowOnAPhone() {
		String html = render("email/weekly-summary", "de");
		int media = html.indexOf("@media (max-width: 620px)");
		assertThat(media).isNotNegative();
		String phoneRules = html.substring(media, html.indexOf("@media", media + 1));
		// No rule of the phone breakpoint that targets a tile may stack or stretch it.
		phoneRules.lines()
				.filter(line -> line.contains(".hn-stat"))
				.forEach(line -> assertThat(line.replace(" ", ""))
						.as(line)
						.doesNotContain("display:block")
						.doesNotContain("width:100%"));
		assertThat(countOf(html, "class=\"hn-stat\"")).isEqualTo(3);
	}

	/**
	 * The sprint card is one link. Its anchor must close inside the card's own
	 * cell, after the burn-down table, or mail clients cut the link short.
	 */
	@Test
	void theSprintCardLinkWrapsTheWholeCard() {
		String html = render("email/weekly-summary", "de");
		int open = html.indexOf("href=\"https://track.asta.hn/board/b12\"");
		assertThat(open).isNotNegative();
		String card = html.substring(open, html.indexOf("</a>", open));
		assertThat(countOf(card, "<td")).isEqualTo(countOf(card, "</td>"));
		assertThat(countOf(card, "<table")).isEqualTo(countOf(card, "</table>"));
		assertThat(card).contains("hn-eyebrow").contains("<table");
		// Nothing but whitespace between the anchor's end and the end of the card's cell.
		assertThat(html.substring(open + card.length(), html.indexOf("</td>", open + card.length())).strip())
				.isEqualTo("</a>");
	}

	private static int countOf(String haystack, String needle) {
		int count = 0;
		for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
			count++;
		}
		return count;
	}

	private String render(String template, String locale) {
		return mail.render(engine, EmailFixtures.templateOf(template),
				EmailFixtures.model(template, locale));
	}
}
