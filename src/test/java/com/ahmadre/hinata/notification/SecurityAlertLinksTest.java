package com.ahmadre.hinata.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import com.ahmadre.hinata.common.UserWords;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.me.RefreshSession;
import com.ahmadre.hinata.me.RefreshSessionRepository;
import com.ahmadre.hinata.me.SessionService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.me.UserEvents;

/**
 * A security alert opens the settings page it is about, not the settings index:
 * a sign-in on a new device leads to the list of sessions, where it can be ended.
 */
class SecurityAlertLinksTest {

	@Test
	void aSignInOnANewDeviceLeadsToTheSessions() {
		RefreshSessionRepository sessions = mock(RefreshSessionRepository.class);
		when(sessions.findByUserIdOrderByLastActiveAtDesc("u1")).thenReturn(List.of());
		when(sessions.save(any(RefreshSession.class))).thenAnswer(call -> call.getArgument(0));
		NotificationService notifications = mock(NotificationService.class);
		UserWords words = mock(UserWords.class);
		SessionService service = new SessionService(sessions, new HinataProperties(), mock(UserEvents.class),
				notifications, words, mock(ApplicationEventPublisher.class));
		User user = User.builder().id("u1").build();

		service.start(user, "203.0.113.7", "hinata/11.3 (iPhone; iOS 27.3)");

		verify(notifications).notifySecurityAlert(eq(user), any(), any(), eq("/settings?section=sessions"));
	}

	@Test
	void aMailLinkWithoutConnectKeepsTheSectionAndAddsTheServer() {
		HinataProperties props = new HinataProperties();
		props.setBaseUrl("https://api.example.org");
		props.setWebBaseUrl("https://app.example.org");
		GatewayService gateway = new GatewayService(props, mock(ConnectEnrollmentRepository.class),
				mock(ConnectHandshakeRepository.class));

		String link = gateway.relayLink(NotificationService.SECURITY_LINK, null);

		// One query, not "?section=security?token=…".
		assertThat(link).startsWith("https://app.example.org/settings?section=security&token=")
				.contains("&server=https%3A%2F%2Fapi.example.org")
				.containsOnlyOnce("?");
	}

	@Test
	void theLinksNameSectionsOfTheSettings() {
		assertThat(NotificationService.SECURITY_LINK).isEqualTo("/settings?section=security");
		assertThat(NotificationService.SESSIONS_LINK).isEqualTo("/settings?section=sessions");
	}
}
