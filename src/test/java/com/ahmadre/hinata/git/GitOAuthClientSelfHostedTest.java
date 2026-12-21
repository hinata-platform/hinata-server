package com.ahmadre.hinata.git;

import com.ahmadre.hinata.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * A connection whose server is no longer approved gets no further calls: the
 * check runs before any request is built, so these tests need no network.
 */
class GitOAuthClientSelfHostedTest {

	private final GitOAuthClient api = new GitOAuthClient(mock(GitIntegrationSettings.class),
			new SelfHostedGitHosts(List.of("gitlab=gitlab.example.com")));

	@Test
	void registerWebhook_onAHostOffTheList_isRefused() {
		assertThatThrownBy(() -> api.registerWebhook("gitlab", "git.removed.example", "tok", "team", "api",
				"https://hinata.example/cb", "secret"))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.hostNotAllowed");
	}

	@Test
	void registerWebhook_withAProviderTheHostWasNotApprovedFor_isRefused() {
		assertThatThrownBy(() -> api.registerWebhook("github", "gitlab.example.com", "tok", "team", "api",
				"https://hinata.example/cb", "secret"))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.hostNotAllowed");
	}

	@Test
	void mergePr_onAHostOffTheList_isRefused() {
		assertThatThrownBy(() -> api.mergePr("gitlab", "git.removed.example", "tok", "team", "api", 7))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.hostNotAllowed");
	}

	@Test
	void commitStats_onAHostOffTheList_areEmpty() {
		assertThat(api.commitStats("gitlab", "git.removed.example", "tok", "team", "api", "abc123"))
				.isEqualTo(GitOAuthClient.CommitStats.NONE);
	}

	@Test
	void deleteWebhook_onAHostOffTheList_doesNothing() {
		api.deleteWebhook("gitlab", "git.removed.example", "tok", "team", "api", "42");
	}
}
