package com.ahmadre.hinata.git;

import com.ahmadre.hinata.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Which API a connection's calls go to, and that a connection whose server is
 * no longer approved gets no further calls. The base is checked before any
 * request is built, so these tests need no network.
 */
class GitOAuthClientSelfHostedTest {

	private final GitOAuthClient api = new GitOAuthClient(mock(GitIntegrationSettings.class),
			new SelfHostedGitHosts(List.of("gitlab=gitlab.example.com")));

	@Test
	void apiBase_ofAnApprovedHost_isThatServersApi() {
		GitOAuthClient client = new GitOAuthClient(mock(GitIntegrationSettings.class),
				new SelfHostedGitHosts(List.of("gitlab=gitlab.example.com", "github=ghe.example.com:8443")));

		assertThat(client.apiBase("gitlab", "gitlab.example.com")).isEqualTo("https://gitlab.example.com/api/v4");
		assertThat(client.apiBase("github", "ghe.example.com:8443")).isEqualTo("https://ghe.example.com:8443/api/v3");
	}

	@Test
	void apiBase_withoutAHost_isThePublicApi() {
		assertThat(api.apiBase("github", null)).isEqualTo("https://api.github.com");
		assertThat(api.apiBase("gitlab", null)).isEqualTo("https://gitlab.com/api/v4");
		assertThat(api.apiBase("bitbucket", null)).isEqualTo("https://api.bitbucket.org/2.0");
	}

	@Test
	void apiBase_ofAHostOffTheListOrForAnotherProvider_isRefused() {
		for (String[] call : List.of(new String[] { "gitlab", "git.removed.example" },
				new String[] { "github", "gitlab.example.com" }, new String[] { "bitbucket", "gitlab.example.com" })) {
			assertThatThrownBy(() -> api.apiBase(call[0], call[1]))
					.as(String.join(" ", call))
					.isInstanceOf(ApiException.class)
					.hasMessageContaining("error.git.hostNotAllowed");
		}
	}

	@Test
	void aBodyLargerThanTheLimitIsRefused() throws Exception {
		GitOAuthClient.LimitedStringBody body = new GitOAuthClient.LimitedStringBody(4);
		body.onSubscribe(new java.util.concurrent.Flow.Subscription() {
			@Override
			public void request(long n) {
			}

			@Override
			public void cancel() {
			}
		});
		body.onNext(List.of(java.nio.ByteBuffer.wrap("abc".getBytes())));
		body.onNext(List.of(java.nio.ByteBuffer.wrap("de".getBytes())));

		assertThat(body.getBody().toCompletableFuture()).isCompletedExceptionally();
	}

	@Test
	void aBodyWithinTheLimitIsRead() throws Exception {
		GitOAuthClient.LimitedStringBody body = new GitOAuthClient.LimitedStringBody(16);
		body.onSubscribe(new java.util.concurrent.Flow.Subscription() {
			@Override
			public void request(long n) {
			}

			@Override
			public void cancel() {
			}
		});
		body.onNext(List.of(java.nio.ByteBuffer.wrap("{\"id\":1}".getBytes())));
		body.onComplete();

		assertThat(body.getBody().toCompletableFuture().get()).isEqualTo("{\"id\":1}");
	}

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
