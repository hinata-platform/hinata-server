package com.ahmadre.hinata.git;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.issue.IssueService;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.user.UserRepository;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A webhook from a self-hosted server counts only while that server is approved. */
class GitWebhookSelfHostedTest {

	private static final byte[] NOTE = """
			{"project":{"path_with_namespace":"team/api"}}""".getBytes(StandardCharsets.UTF_8);

	private final ProjectRepository projects = mock(ProjectRepository.class);
	private final GitWebhookService webhooks = new GitWebhookService(projects, mock(GitDevInfoRepository.class),
			mock(IssueService.class), mock(GitService.class), mock(GitOAuthClient.class), mock(GitCommitLedger.class),
			mock(UserRepository.class), new SelfHostedGitHosts(List.of("gitlab=git.approved.example")));

	private void connectedOn(String apiHost) {
		Project.Git git = Project.Git.builder().id("r1").provider("gitlab").owner("team").repo("api")
				.apiHost(apiHost).webhookSecret("s3cret").build();
		Project project = Project.builder().id("p1").key("HP").git(git).build();
		when(projects.findByGit_ProviderAndGit_OwnerIgnoreCaseAndGit_RepoIgnoreCase(anyString(), anyString(),
				anyString())).thenReturn(List.of(project));
		when(projects.findByExtraRepos_ProviderAndExtraRepos_OwnerIgnoreCaseAndExtraRepos_RepoIgnoreCase(anyString(),
				anyString(), anyString())).thenReturn(List.of());
	}

	@Test
	void aDeliveryFromAnApprovedServerIsAccepted() {
		connectedOn("git.approved.example");

		assertThatCode(() -> webhooks.handleGitlab(NOTE, "Note Hook", "s3cret")).doesNotThrowAnyException();
	}

	@Test
	void aDeliveryFromAServerTakenOffTheListIsRefused() {
		connectedOn("git.removed.example");

		assertThatThrownBy(() -> webhooks.handleGitlab(NOTE, "Note Hook", "s3cret"))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.webhookSignature");
	}

	@Test
	void aDeliveryWithoutTheSecretIsRefused() {
		connectedOn("git.approved.example");

		assertThatThrownBy(() -> webhooks.handleGitlab(NOTE, "Note Hook", null))
				.isInstanceOf(ApiException.class);
	}
}
