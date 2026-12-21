package com.ahmadre.hinata.git;

import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.issue.IssueService;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectService;
import com.ahmadre.hinata.richtext.RichTextService;
import com.ahmadre.hinata.timetracking.TimeTrackingService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Connecting several repos of one owner, or several URLs with one token, in one call. */
class GitServiceConnectManyTest {

	private ProjectService projects;
	private GitOAuthClient api;
	private GitOAuthSessionRepository sessions;
	private GitService git;
	private Project project;
	private final User lead = User.builder().id("u1").build();

	@BeforeEach
	void setUp() {
		projects = mock(ProjectService.class);
		api = mock(GitOAuthClient.class);
		sessions = mock(GitOAuthSessionRepository.class);
		GitIntegrationSettings config = mock(GitIntegrationSettings.class);
		when(config.publicApiBase()).thenReturn("https://api.example.test/api/v1");
		git = new GitService(projects, mock(IssueService.class), mock(RichTextService.class),
				mock(GitDevInfoRepository.class), config, api, sessions, mock(TimeTrackingService.class),
				mock(UserService.class), mock(AuditService.class), Clock.systemUTC(),
				new SelfHostedGitHosts(List.of("gitlab=gitlab.example.com", "github=ghe.example.com:8443")));
		project = Project.builder().id("p1").key("HP").workflowStates(new ArrayList<>()).build();
		when(projects.get("p1")).thenReturn(project);
		when(projects.save(any(Project.class))).thenAnswer(call -> call.getArgument(0));
		when(api.registerWebhook(anyString(), any(), anyString(), anyString(), anyString(), anyString(), anyString()))
				.thenReturn("hook");
		GitOAuthSession session = GitOAuthSession.builder().state("s1").userId("u1").projectId("p1")
				.provider("github").status(GitOAuthSession.Status.AUTHORIZED).token("tok").build();
		when(sessions.findById("s1")).thenReturn(Optional.of(session));
	}

	@Test
	void connect_withSeveralRepos_connectsEachOnceAndRegistersAWebhookPerRepo() {
		Project saved = git.connect("p1", "github", "acme", List.of("api", "web", " API ", ""), "s1", lead);

		assertThat(saved.allRepos()).extracting(Project.Git::getRepo).containsExactly("api", "web");
		assertThat(saved.getGit().getRepo()).isEqualTo("api");
		assertThat(saved.allRepos()).allSatisfy(g -> assertThat(g.getMethod()).isEqualTo("oauth"));
		assertThat(saved.allRepos()).extracting(Project.Git::getId).doesNotHaveDuplicates();
		verify(api, times(2)).registerWebhook(eq("github"), eq(null), eq("tok"), eq("acme"), anyString(), anyString(),
				anyString());
		verify(projects, times(1)).save(project);
		verify(sessions).deleteById("s1");
	}

	@Test
	void connect_whenSomeAreConnectedAlready_addsOnlyTheNewOnes() {
		git.connect("p1", "github", "acme", List.of("api"), "s1", lead);

		Project saved = git.connect("p1", "github", "acme", List.of("api", "web"), "s1", lead);

		assertThat(saved.allRepos()).extracting(Project.Git::getRepo).containsExactly("api", "web");
	}

	@Test
	void connect_whenAllAreConnectedAlready_isAConflict() {
		git.connect("p1", "github", "acme", List.of("api", "web"), "s1", lead);

		assertThatThrownBy(() -> git.connect("p1", "github", "acme", List.of("web", "api"), "s1", lead))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.alreadyConnected");
	}

	@Test
	void connect_withNoRepo_isABadRequest() {
		assertThatThrownBy(() -> git.connect("p1", "github", "acme", List.of(" "), "s1", lead))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.repoRequired");
		verify(projects, never()).save(any());
	}

	@Test
	void connect_withMoreThanTheLimit_isABadRequest() {
		List<String> many = IntStream.rangeClosed(1, GitService.MAX_REPOS_PER_CONNECT + 1)
				.mapToObj(i -> "repo-" + i).toList();

		assertThatThrownBy(() -> git.connect("p1", "github", "acme", many, "s1", lead))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.tooManyRepos");
		verify(api, never()).registerWebhook(anyString(), any(), anyString(), anyString(), anyString(), anyString(),
				anyString());
	}

	@Test
	void connectToken_withSeveralUrlsOnOneHost_connectsEach() {
		Project saved = git.connectToken("p1", List.of(
				"https://gitlab.example.com/team/api.git",
				"https://gitlab.example.com/team/web"), "glpat-x", lead);

		assertThat(saved.allRepos()).extracting(Project.Git::getRepo).containsExactly("api", "web");
		assertThat(saved.allRepos()).allSatisfy(g -> {
			assertThat(g.getProvider()).isEqualTo("gitlab");
			assertThat(g.getOwner()).isEqualTo("team");
			assertThat(g.getMethod()).isEqualTo("token");
			assertThat(g.getApiHost()).isEqualTo("gitlab.example.com");
		});
	}

	@Test
	void connectToken_withUrlsOnDifferentHosts_isABadRequest() {
		assertThatThrownBy(() -> git.connectToken("p1", List.of(
				"https://gitlab.example.com/team/api",
				"https://git.other.example/team/web"), "glpat-x", lead))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.mixedHosts");
		verify(projects, never()).save(any());
	}

	@Test
	void connect_registersWebhooksConcurrently() {
		CountDownLatch bothInFlight = new CountDownLatch(2);
		when(api.registerWebhook(anyString(), any(), anyString(), anyString(), anyString(), anyString(), anyString()))
				.thenAnswer(call -> {
					bothInFlight.countDown();
					// Only returns a hook id when a second registration runs at the same time.
					return bothInFlight.await(5, TimeUnit.SECONDS) ? "hook" : null;
				});

		Project saved = git.connect("p1", "github", "acme", List.of("api", "web"), "s1", lead);

		assertThat(saved.allRepos()).allSatisfy(g -> assertThat(g.getWebhookId()).isEqualTo("hook"));
	}

	@Test
	void connect_withAnUnsafeRepoName_isABadRequest() {
		for (String unsafe : List.of("neu?", "..", "a/b", "x#y")) {
			assertThatThrownBy(() -> git.connect("p1", "github", "acme", List.of("api", unsafe), "s1", lead))
					.as(unsafe)
					.isInstanceOf(ApiException.class)
					.hasMessageContaining("error.git.invalidRepo");
		}
		verify(api, never()).registerWebhook(anyString(), any(), anyString(), anyString(), anyString(), anyString(),
				anyString());
		verify(projects, never()).save(any());
	}

	@Test
	void connect_withAGitLabSubgroupOwner_isAccepted() {
		GitOAuthSession session = GitOAuthSession.builder().state("s2").userId("u1").projectId("p1")
				.provider("gitlab").status(GitOAuthSession.Status.AUTHORIZED).token("tok").build();
		when(sessions.findById("s2")).thenReturn(Optional.of(session));

		Project saved = git.connect("p1", "gitlab", "group/sub", List.of("api"), "s2", lead);

		assertThat(saved.getGit().getOwner()).isEqualTo("group/sub");
	}

	@Test
	void connectToken_takesTheProviderFromTheHostNotThePath() {
		Project saved = git.connectToken("p1", List.of(
				"https://github.com/acme/app",
				"https://github.com/acme/gitlab-mirror",
				"https://gitlab.com@github.com/acme/bitbucket-tools"), "ghp-x", lead);

		assertThat(saved.allRepos()).extracting(Project.Git::getProvider).containsOnly("github");
	}

	@Test
	void connectToken_withAnUnsafeRepoName_isABadRequest() {
		assertThatThrownBy(() -> git.connectToken("p1", List.of("https://bitbucket.org/ws/neu?"), "x", lead))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.invalidRepo");
		verify(projects, never()).save(any());
	}

	@Test
	void connectToken_onAnUnapprovedHost_isABadRequest() {
		for (String url : List.of("https://gitlab.firma.de/team/api", "https://ghe.example.com/team/api",
				"https://gitlab.example.com:8443/team/api", "http://localhost/team/api")) {
			assertThatThrownBy(() -> git.connectToken("p1", List.of(url), "glpat-x", lead))
					.as(url)
					.isInstanceOf(ApiException.class)
					.hasMessageContaining("error.git.hostNotAllowed");
		}
		verify(api, never()).registerWebhook(anyString(), any(), anyString(), anyString(), anyString(),
				anyString(), anyString());
		verify(projects, never()).save(any());
	}

	@Test
	void connectToken_onAnApprovedHost_registersTheWebhooksThere() {
		Project saved = git.connectToken("p1", List.of(
				"https://ghe.example.com:8443/acme/api",
				"https://ghe.example.com:8443/acme/web.git"), "ghp-x", lead);

		assertThat(saved.allRepos()).allSatisfy(g -> {
			assertThat(g.getProvider()).isEqualTo("github");
			assertThat(g.getApiHost()).isEqualTo("ghe.example.com:8443");
			assertThat(g.getWebhookId()).isEqualTo("hook");
		});
		verify(api, times(2)).registerWebhook(eq("github"), eq("ghe.example.com:8443"), eq("ghp-x"), eq("acme"),
				anyString(), anyString(), anyString());
	}

	@Test
	void connectToken_onASelfHostedGitLab_keepsTheWholeGroupPath() {
		Project saved = git.connectToken("p1", List.of("https://gitlab.example.com/group/sub/api.git"),
				"glpat-x", lead);

		assertThat(saved.getGit().getOwner()).isEqualTo("group/sub");
		assertThat(saved.getGit().getRepo()).isEqualTo("api");
	}

	@Test
	void connectToken_withoutOwnerAndRepo_isABadRequest() {
		for (String url : List.of("https://github.com/repo", "github.com", "https://github.com/acme/api/tree/main",
				"https://gitlab.example.com/app")) {
			assertThatThrownBy(() -> git.connectToken("p1", List.of(url), "x", lead))
					.as(url)
					.isInstanceOf(ApiException.class)
					.hasMessageContaining("error.git.invalidRepoUrl");
		}
		verify(projects, never()).save(any());
	}

	@Test
	void connectToken_onAGitLabPageBelowTheRepo_takesTheRepo() {
		Project saved = git.connectToken("p1", List.of("https://gitlab.example.com/group/app/-/tree/main"),
				"glpat-x", lead);

		assertThat(saved.getGit().getOwner()).isEqualTo("group");
		assertThat(saved.getGit().getRepo()).isEqualTo("app");
	}

	@Test
	void connectToken_keepsTheWwwOfASelfHostedServer() {
		assertThatThrownBy(() -> git.connectToken("p1", List.of("https://www.gitlab.example.com/team/api"), "x", lead))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.git.hostNotAllowed");
	}

	@Test
	void connectToken_onACloudHost_keepsNoApiHost() {
		Project saved = git.connectToken("p1", List.of("https://github.com/acme/api"), "ghp-x", lead);

		assertThat(saved.getGit().getApiHost()).isNull();
	}

	@Test
	void connectToken_onTheCloudHost_registersTheWebhooks() {
		git.connectToken("p1", List.of("https://github.com/acme/api", "https://www.github.com/acme/web"),
				"ghp-x", lead);

		verify(api, times(2)).registerWebhook(eq("github"), eq(null), eq("ghp-x"), eq("acme"), anyString(), anyString(),
				anyString());
	}
}
