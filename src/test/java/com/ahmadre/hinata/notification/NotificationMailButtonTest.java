package com.ahmadre.hinata.notification;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.ahmadre.hinata.board.SprintRepository;
import com.ahmadre.hinata.common.UserWordsFixture;
import com.ahmadre.hinata.issue.IssueRepository;
import com.ahmadre.hinata.me.NotificationPreferences;
import com.ahmadre.hinata.project.ProjectReach;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.richtext.RichTextService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;

/**
 * What the button of each kind of mail says, as the service sends it: named after where the
 * button leads, "Open issue" only on an issue.
 */
class NotificationMailButtonTest {

	private UserRepository users;
	private MailService mail;
	private NotificationService service;

	private final User person = User.builder().id("u-1").username("u-1").displayName("Alex")
			.email("person@example.test").active(true).locale("de").build();

	@BeforeEach
	void setUp() {
		users = mock(UserRepository.class);
		mail = mock(MailService.class);
		ProjectReach reach = mock(ProjectReach.class);
		lenient().when(reach.whoCanSee(anyString(), any())).thenAnswer(
				call -> new java.util.HashSet<String>(call.getArgument(1)));
		lenient().when(users.findById(anyString())).thenReturn(Optional.empty());
		lenient().when(users.findById(person.getId())).thenReturn(Optional.of(person));
		lenient().when(users.findAllById(org.mockito.ArgumentMatchers.<Iterable<String>>any())).thenAnswer(call -> {
			List<User> found = new ArrayList<>();
			for (String id : call.<Iterable<String>>getArgument(0)) {
				users.findById(id).ifPresent(found::add);
			}
			return found;
		});
		NotificationPreferences prefs = NotificationPreferences.defaults();
		for (String event : NotificationPreferences.EVENTS) {
			prefs.getEvents().put(event, new NotificationPreferences.Channel(true, true));
		}
		person.setNotificationPreferences(prefs);
		service = new NotificationService(mock(NotificationRepository.class), users, mail, mock(PushService.class),
				mock(GatewayService.class), new RichTextService(), reach,
				new com.ahmadre.hinata.issue.IssueReach(reach),
				new IssueChangeRenderer(users, mock(SprintRepository.class), mock(IssueRepository.class),
						mock(ProjectRepository.class), UserWordsFixture.real()),
				UserWordsFixture.real(), NotificationDaysFixture.weekday(), mock(IssueDigestService.class),
				mock(com.ahmadre.hinata.block.BlockService.class));
	}

	private void sentWithButton(String caption, String eyebrow) {
		verify(mail).sendNotification(eq(person.getEmail()), anyString(), anyString(), anyString(), any(),
				eq(caption), eq("de"), eq(eyebrow));
	}

	/** As above, for a fan-out, which sends through the overload that can carry an issue's changes. */
	private void fannedOutWithButton(String caption, String eyebrow) {
		verify(mail).sendNotification(eq(person.getEmail()), anyString(), anyString(), anyString(), any(),
				eq(caption), eq("de"), eq(eyebrow), any());
	}

	@Test
	void aNewSignInOpensTheSessions() {
		service.notifySecurityAlert(person, "Neue Anmeldung", "Neue Anmeldung bei deinem Konto: Hinata-App · iOS.",
				NotificationService.SESSIONS_LINK);

		sentWithButton("Sitzungen ansehen", "email.eyebrow.SECURITY_ALERT");
	}

	@Test
	void anotherSecurityAlertOpensTheSecuritySettings() {
		service.notifySecurityAlert(person, "Passwort geändert", "Dein Passwort wurde geändert.");

		sentWithButton("Sicherheit öffnen", "email.eyebrow.SECURITY_ALERT");
	}

	@Test
	void anAbsenceRequestOpensTheRequest() {
		service.notifyTimeOffRequested(Set.of(person.getId()), "Sam", "/time/absences?scope=inbox&request=r-1");

		fannedOutWithButton("Antrag öffnen", "email.eyebrow.TIME_OFF_REQUESTED");
	}

	@Test
	void aDecidedTimesheetOpensTheTimesheet() {
		service.notifyTimesheetDecided(person, NotificationService.TimesheetEvent.APPROVED, "August 2026",
				"/time/timesheet?date=2026-08-01");

		sentWithButton("Stundenzettel öffnen", "email.eyebrow.TIMESHEET_APPROVED");
	}

	@Test
	void aModerationCaseOpensTheCase() {
		service.notifyPeople(Notification.Type.MODERATION_CASE_OPENED, List.of(person), "/moderation/cases/c-1",
				reader -> new PersonalNotice("Neue Meldung", "Etwas wurde gemeldet.", "Moderation", "Neue Meldung"),
				null);

		sentWithButton("Meldung öffnen", "email.eyebrow.MODERATION_CASE_OPENED");
	}

	@Test
	void aNoticeAboutAnIssueOpensTheIssue() {
		service.notifyTimeEstimateReached(Set.of(person.getId()), "ACME-42", "p-1", 100, 600, 600);

		fannedOutWithButton("Vorgang öffnen", "email.eyebrow.TIME_ESTIMATE_REACHED");
	}

	@Test
	void aMailToABareAddressHasNoButtonAndANeutralCaption() {
		service.mailWorded("someone@example.test", java.util.Locale.GERMAN, "Titel", "Text");

		verify(mail).sendNotification(eq("someone@example.test"), anyString(), anyString(), anyString(),
				eq(null), eq("In Hinata öffnen"), eq("de"), eq(null));
	}
}
