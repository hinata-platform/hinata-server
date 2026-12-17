package com.ahmadre.hinata.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.ahmadre.hinata.common.UserWords;
import com.ahmadre.hinata.common.UserWordsFixture;

/**
 * The caption of a mail's button names what the button opens. "Open issue" on a mail about a new
 * sign-in sent the reader looking for an issue that does not exist.
 */
class MailButtonsTest {

	private static final Locale[] SUPPORTED = {Locale.ENGLISH, Locale.GERMAN, Locale.CHINESE,
			Locale.forLanguageTag("hi"), Locale.forLanguageTag("es"), Locale.JAPANESE,
			Locale.FRENCH, Locale.forLanguageTag("ru"), Locale.forLanguageTag("ar")};

	/** Each language's own file, without falling back to the machine's language. */
	private static final ResourceBundle.Control EXACT =
			ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES);

	private final UserWords words = UserWordsFixture.real();

	private String german(String link) {
		return words.in(Locale.GERMAN, MailButtons.labelKey(link));
	}

	@ParameterizedTest(name = "{0} -> {1}")
	@CsvSource(delimiter = '|', value = {
			// security
			"/settings?section=sessions | Sitzungen ansehen",
			"/settings?section=security | Sicherheit öffnen",
			"/settings?section=notifications&focus=schedule | Benachrichtigungen einstellen",
			// absences
			"/time/absences?scope=inbox&request=r1 | Antrag öffnen",
			"/time/absences?scope=requests&request=r1 | Antrag öffnen",
			"/time/absences?scope=balances | Abwesenheiten öffnen",
			"/time/absences?scope=team | Abwesenheiten öffnen",
			// time tracking
			"/time/timesheet?date=2026-08-01&project=p1 | Stundenzettel öffnen",
			"/timesheet?date=2026-08-01 | Stundenzettel öffnen",
			"/time/approvals | Freigaben öffnen",
			"/time/shared?box=sent | Geteilte Einträge öffnen",
			"/time/reports?saved=r1 | Bericht öffnen",
			"/time/calendar?date=2026-08-01&entry=w1 | Kalender öffnen",
			"/time/invoices | Rechnungen öffnen",
			"/time | Zeiterfassung öffnen",
			"/organization?section=corrections | Korrekturen öffnen",
			"/projects/p1/settings?section=timeTracking | Budget ansehen",
			// shifts
			"/shifts/events/e1?shift=s1 | Schicht öffnen",
			"/shifts/events/e1 | Event öffnen",
			"/shifts | Schichten öffnen",
			// moderation
			"/moderation/cases/c1 | Meldung öffnen",
			"/moderation | Moderation öffnen",
			"/admin?section=moderation | Moderation öffnen",
			"/notices/c1 | Hinweis öffnen",
			// issues, boards, teams, projects
			"/issues/ACME-42 | Vorgang öffnen",
			"/issues/ACME-42?comment=c1 | Vorgang öffnen",
			"/issues?assignee=u1 | Vorgänge öffnen",
			"/issues?projectId=p1 | Vorgänge öffnen",
			"/watched | Vorgänge öffnen",
			"/boards/b1 | Board öffnen",
			"/board/b1 | Board öffnen",
			"/teams/t1 | Team öffnen",
			"/projects/p1/boards | Projekt öffnen",
	})
	void theCaptionNamesWhatTheLinkOpens(String link, String caption) {
		assertThat(german(link)).isEqualTo(caption);
	}

	@Test
	void aRouteWithoutACaptionOfItsOwnGetsTheNeutralOne() {
		assertThat(MailButtons.labelKey(null)).isEqualTo(MailButtons.FALLBACK);
		assertThat(MailButtons.labelKey("")).isEqualTo(MailButtons.FALLBACK);
		assertThat(MailButtons.labelKey("https://example.org/issues/ACME-1")).isEqualTo(MailButtons.FALLBACK);
		assertThat(german("/some/route/nobody/named")).isEqualTo("In Hinata öffnen");
		assertThat(words.in(Locale.ENGLISH, MailButtons.labelKey("/login"))).isEqualTo("Open in Hinata");
	}

	/** "Open issue" is said only where the button leads to one issue. */
	@Test
	void onlyAnIssueIsOpenedAsAnIssue() {
		String issueCaption = words.in(Locale.GERMAN, "notify.cta.openIssue");
		for (String link : new String[] {"/settings?section=sessions", "/settings?section=security", "/time",
				"/time/approvals", "/shifts", "/moderation", "/issues", "/watched", "/boards/b1", "/teams/t1",
				"/unknown", "/organization"}) {
			assertThat(german(link)).as(link).isNotEqualTo(issueCaption);
		}
		assertThat(words.in(Locale.GERMAN, MailButtons.FALLBACK)).isNotEqualTo(issueCaption);
		assertThat(words.in(Locale.GERMAN, "email.cta.open")).isNotEqualTo(issueCaption);
	}

	/** Every caption the class can name exists in every language the server ships. */
	@Test
	void everyCaptionIsTranslatedEverywhere() throws IOException {
		Set<String> keys = new TreeSet<>();
		Matcher found = Pattern.compile("\"((?:notify\\.cta|moderation\\.notice)\\.[A-Za-z]+)\"")
				.matcher(Files.readString(Path.of("src/main/java/com/ahmadre/hinata/notification/MailButtons.java")));
		while (found.find()) {
			keys.add(found.group(1));
		}
		assertThat(keys).contains("notify.cta.open", "notify.cta.openIssue", "notify.cta.viewSessions");
		for (Locale locale : SUPPORTED) {
			ResourceBundle bundle = ResourceBundle.getBundle("messages", locale, EXACT);
			for (String key : keys) {
				assertThat(bundle.containsKey(key)).as("%s must contain %s", locale, key).isTrue();
				if (!Locale.ENGLISH.equals(locale)) {
					assertThat(bundle.getString(key)).as("%s %s must be its own language", locale, key)
							.isNotEqualTo(ResourceBundle.getBundle("messages", Locale.ROOT, EXACT).getString(key));
				}
			}
		}
	}

	/** Every notice type has its own eyebrow in every language, or the mail prints a raw key. */
	@Test
	void everyNotificationTypeHasAnEyebrowEverywhere() {
		for (Locale locale : SUPPORTED) {
			ResourceBundle bundle = ResourceBundle.getBundle("email-messages", locale, EXACT);
			Arrays.stream(Notification.Type.values()).map(type -> "email.eyebrow." + type.name()).forEach(key ->
					assertThat(bundle.containsKey(key)).as("%s must contain %s", locale, key).isTrue());
		}
	}
}
