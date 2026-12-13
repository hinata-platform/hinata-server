package com.ahmadre.hinata.git;

import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.issue.IssueService;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectService;
import com.ahmadre.hinata.richtext.RichTextService;
import com.ahmadre.hinata.timetracking.TimeTrackingService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.time.Clock;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Without a real token secret no Git connection starts, and the refusal tells the admin what to set, in every language. */
@ExtendWith(MockitoExtension.class)
class GitSecretRequiredTest {

	private static final String KEY = "error.git.tokenSecretMissing";

	@Mock private ProjectService projects;
	@Mock private IssueService issues;
	@Mock private RichTextService richText;
	@Mock private GitDevInfoRepository devInfos;
	@Mock private TokenCipher cipher;
	@Mock private GitIntegrationSettings config;
	@Mock private GitOAuthClient api;
	@Mock private GitOAuthSessionRepository oauthSessions;
	@Mock private TimeTrackingService timeTracking;
	@Mock private UserService users;
	@Mock private AuditService audit;
	@Mock private Clock clock;

	@InjectMocks private GitService git;

	private final User lead = User.builder().id("u1").build();

	private void leadOfAProjectWithoutASecret() {
		when(projects.get("p1")).thenReturn(Project.builder().id("p1").key("HP").build());
		when(config.tokenSecretConfigured()).thenReturn(false);
	}

	@Test
	void connectToken_withoutASecret_isRefusedBeforeAnythingIsStored() {
		leadOfAProjectWithoutASecret();

		assertThatThrownBy(() -> git.connectToken("p1", "https://github.com/acme/app", "ghp_x", lead))
				.isInstanceOf(GitSecretMissingException.class)
				.extracting("messageKey").isEqualTo(KEY);

		verifyNoInteractions(cipher);
		verify(projects, never()).save(any());
	}

	@Test
	void oauthStart_withoutASecret_isRefusedBeforeASessionIsOpened() {
		leadOfAProjectWithoutASecret();

		assertThatThrownBy(() -> git.oauthStart("p1", "github", lead))
				.isInstanceOf(GitSecretMissingException.class)
				.extracting("messageKey").isEqualTo(KEY);

		verifyNoInteractions(oauthSessions);
	}

	@Test
	void everyMessageBundle_namesTheSecretAndItsLength() throws Exception {
		for (String suffix : List.of("", "_ar", "_de", "_es", "_fr", "_hi", "_ja", "_ru", "_zh")) {
			Properties bundle = new Properties();
			try (InputStream in = getClass().getResourceAsStream("/messages" + suffix + ".properties")) {
				assertThat(in).as("messages%s.properties", suffix).isNotNull();
				bundle.load(new InputStreamReader(in, StandardCharsets.UTF_8));
			}
			String text = new MessageFormat(bundle.getProperty(KEY, "")).format(new Object[0]);

			assertThat(text).as("messages%s.properties", suffix)
					.contains("HINATA_GIT_TOKEN_SECRET")
					.contains("32")
					.doesNotContain("''");
		}
	}
}
