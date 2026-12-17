package com.ahmadre.hinata.me;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import com.ahmadre.hinata.common.UserWordsFixture;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.user.User;

/**
 * What a session says about the device it was opened on, in the session list and in the mail
 * about a new sign-in: the platform when the user agent names one, and no placeholder when it
 * does not.
 */
class SessionUserAgentTest {

	/** What the native apps send today: Dart's default agent, which names no platform. */
	private static final String DART_AGENT = "Dart/3.10 (dart:io)";

	private RefreshSessionRepository sessions;
	private NotificationService notifications;
	private SessionService service;

	private final User user = User.builder().id("u-1").locale("de").build();

	@BeforeEach
	void setUp() {
		sessions = mock(RefreshSessionRepository.class);
		when(sessions.save(any(RefreshSession.class))).thenAnswer(call -> call.getArgument(0));
		notifications = mock(NotificationService.class);
		service = new SessionService(sessions, new HinataProperties(), mock(UserEvents.class), notifications,
				UserWordsFixture.real(), mock(ApplicationEventPublisher.class));
	}

	private String signInText(String agent) {
		when(sessions.findByUserIdOrderByLastActiveAtDesc(user.getId())).thenReturn(List.of());
		service.start(user, "203.0.113.7", agent);
		ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
		verify(notifications).notifySecurityAlert(eq(user), anyString(), body.capture(),
				eq(NotificationService.SESSIONS_LINK));
		return body.getValue();
	}

	@Test
	void theIosAppSignInNamesTheAppAndNoPlaceholder() {
		String text = signInText(DART_AGENT);

		assertThat(text).startsWith("Neue Anmeldung bei deinem Konto: Hinata-App.")
				.doesNotContain("Unknown").doesNotContain("·");
	}

	@Test
	void anAppThatNamesItsPlatformIsShownWithIt() {
		assertThat(signInText("hinata/11.3 (iPhone; iOS 27.3)"))
				.startsWith("Neue Anmeldung bei deinem Konto: Hinata-App · iOS.");
	}

	@Test
	void aBrowserWithoutAPlatformIsABrowser() {
		assertThat(signInText("curl/8.7")).startsWith("Neue Anmeldung bei deinem Konto: Browser.")
				.doesNotContain("Unknown");
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', nullValues = "null", value = {
			"Dart/3.10 (dart:io) | null | hinata app",
			"hinata/11.3 (iPhone; iOS 27.3) | iOS | hinata app",
			"hinata/11.3 (iPad; iPadOS 27.3) | iPadOS | hinata app",
			"hinata/11.3 (Android 16; Pixel 9) | Android | hinata app",
			"hinata/11.3 (Macintosh; macOS 27.3) | macOS | hinata app",
			"hinata/11.3 (Windows 11) | Windows | hinata app",
			"hinata/11.3 (Linux; Ubuntu 26.04) | Linux | hinata app",
			"Mozilla/5.0 (iPhone; CPU iPhone OS 27_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/27.3 Mobile/15E148 Safari/604.1 | iOS | Safari",
			"Mozilla/5.0 (iPhone; CPU iPhone OS 27_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/140.0 Mobile/15E148 Safari/604.1 | iOS | Chrome",
			"Mozilla/5.0 (Linux; Android 16; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36 | Android | Chrome",
			"Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/27.3 Safari/605.1.15 | macOS | Safari",
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36 Edg/140.0 | Windows | Edge",
			"Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0 | Linux | Firefox",
			"Mozilla/5.0 (X11; CrOS x86_64 16000.0.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36 | ChromeOS | Chrome",
	})
	void theAgentIsReadAsPlatformAndClient(String agent, String os, String client) {
		SessionService.Agent parsed = SessionService.parse(agent);

		assertThat(parsed.os()).isEqualTo(os);
		assertThat(parsed.client()).isEqualTo(client);
	}

	/** A session stored with the old placeholder is the same device, so no second alert goes out. */
	@Test
	void aSessionStoredWithThePlaceholderIsStillTheSameDevice() {
		RefreshSession earlier = RefreshSession.builder().userId(user.getId()).kind(RefreshSession.Kind.desktop)
				.os("Unknown").client("hinata app").app("Mobile").build();
		when(sessions.findByUserIdOrderByLastActiveAtDesc(user.getId())).thenReturn(List.of(earlier));

		service.start(user, "203.0.113.7", DART_AGENT);

		verify(notifications, never()).notifySecurityAlert(any(), anyString(), anyString(), anyString());
		assertThat(SessionService.osOf(earlier)).isNull();
	}
}
