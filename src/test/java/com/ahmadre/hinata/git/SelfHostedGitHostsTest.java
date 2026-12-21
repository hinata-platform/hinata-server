package com.ahmadre.hinata.git;

import com.ahmadre.hinata.config.HinataProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The operator's list of self-hosted Git servers this instance may call. */
class SelfHostedGitHostsTest {

	@Test
	void anEmptyListAllowsNoHost() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of());

		assertThat(hosts.providerFor("gitlab.firma.de")).isEmpty();
	}

	@Test
	void anExactEntryNamesTheProviderOfItsHost() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=gitlab.firma.de", " github = GHE.firma.de "));

		assertThat(hosts.providerFor("gitlab.firma.de")).contains("gitlab");
		assertThat(hosts.providerFor("ghe.firma.de")).contains("github");
		assertThat(hosts.providerFor("other.firma.de")).isEmpty();
	}

	@Test
	void aPortIsPartOfTheHost() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=git.firma.de:8443"));

		assertThat(hosts.providerFor("git.firma.de:8443")).contains("gitlab");
		assertThat(hosts.providerFor("git.firma.de")).isEmpty();
	}

	@Test
	void aWildcardCoversDirectSubdomainsButNotTheDomainItself() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=*.firma.de"));

		assertThat(hosts.providerFor("git.firma.de")).contains("gitlab");
		assertThat(hosts.providerFor("a.b.firma.de")).isEmpty();
		assertThat(hosts.providerFor("firma.de")).isEmpty();
		assertThat(hosts.providerFor("evilfirma.de")).isEmpty();
		assertThat(hosts.providerFor("git.firma.de:8443")).isEmpty();
	}

	@Test
	void aHostWithStrayCharactersNeverMatches() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=*.firma.de", "github=ghe.firma.de"));

		for (String host : List.of("x?y.firma.de", "x#y.firma.de", "x\\y.firma.de", "a@b.firma.de", "x y.firma.de",
				"ghe.firma.de?", "GHE.firma.de", "")) {
			assertThat(hosts.providerFor(host)).as(host).isEmpty();
		}
		assertThat(hosts.providerFor(null)).isEmpty();
	}

	@Test
	void aMalformedEntryStopsTheServerWithItsName() {
		for (String entry : List.of("gitlab.firma.de", "bitbucket=git.firma.de", "gitlab=https://git.firma.de",
				"gitlab=git.firma.de/path", "gitlab=*", "gitlab=github.com", "github=gitlab.com", "gitlab=",
				"gitlab=*.firma.de:8443", "gitlab=git.firma.de:99999", "gitlab=git.firma.de:0", "github=api.github.com",
				"gitlab=*.gitlab.com", "gitlab=*.com", "gitlab=" + "a.".repeat(200) + "de")) {
			assertThatThrownBy(() -> new SelfHostedGitHosts(List.of(entry)))
					.as(entry)
					.isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("HINATA_GIT_SELF_HOSTED_HOSTS");
		}
	}

	@Test
	void oneHostListedForTwoProvidersStopsTheServer() {
		assertThatThrownBy(() -> new SelfHostedGitHosts(List.of("gitlab=git.firma.de", "github=git.firma.de")))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_GIT_SELF_HOSTED_HOSTS");
	}

	@Test
	void anExactEntryWinsOverAWildcard() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=*.firma.de", "github=ghe.firma.de"));

		assertThat(hosts.providerFor("ghe.firma.de")).contains("github");
		assertThat(hosts.providerFor("git.firma.de")).contains("gitlab");
	}

	@Test
	void aVeryLongHostIsRefusedWithoutAnError() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=*.firma.de"));

		assertThat(hosts.providerFor("a.".repeat(40_000) + "firma.de")).isEmpty();
	}

	@Test
	void approvalFollowsTheProviderTheHostIsListedFor() {
		SelfHostedGitHosts hosts = new SelfHostedGitHosts(List.of("gitlab=git.firma.de"));

		assertThat(hosts.isApproved("gitlab", "git.firma.de")).isTrue();
		assertThat(hosts.isApproved("github", "git.firma.de")).isFalse();
		assertThat(hosts.isApproved("gitlab", "other.firma.de")).isFalse();
		assertThat(hosts.isApproved("github", null)).isTrue();
	}

	@Test
	void theSettingIsReadAsACommaSeparatedList() {
		HinataProperties properties = new Binder(new MapConfigurationPropertySource(Map.of(
				"hinata.git-integration.self-hosted-hosts", "gitlab=git.firma.de, github=ghe.firma.de:8443")))
				.bind("hinata", HinataProperties.class).get();

		SelfHostedGitHosts hosts = new SelfHostedGitHosts(properties);

		assertThat(hosts.providerFor("git.firma.de")).contains("gitlab");
		assertThat(hosts.providerFor("ghe.firma.de:8443")).contains("github");
	}

	@Test
	void anEmptySettingApprovesNoHost() {
		HinataProperties properties = new Binder(new MapConfigurationPropertySource(Map.of(
				"hinata.git-integration.self-hosted-hosts", "")))
				.bind("hinata", HinataProperties.class).get();

		assertThat(new SelfHostedGitHosts(properties).providerFor("git.firma.de")).isEmpty();
	}

	@Test
	void theApiBaseFollowsTheProvider() {
		assertThat(SelfHostedGitHosts.apiBase("gitlab", "git.firma.de")).isEqualTo("https://git.firma.de/api/v4");
		assertThat(SelfHostedGitHosts.apiBase("github", "ghe.firma.de:8443"))
				.isEqualTo("https://ghe.firma.de:8443/api/v3");
	}
}
