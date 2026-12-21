package com.ahmadre.hinata.git;

import com.ahmadre.hinata.config.HinataProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The self-hosted Git servers (GitLab, GitHub Enterprise) this instance may
 * call with a person's access token, as the operator lists them in
 * {@code HINATA_GIT_SELF_HOSTED_HOSTS}. Each entry names its provider, so the
 * API a token goes to is never guessed from a URL: {@code gitlab=git.example.org},
 * {@code github=ghe.example.org:8443} or {@code gitlab=*.example.org} for every
 * subdomain of one domain. The list is empty by default, which allows none.
 */
@Component
public class SelfHostedGitHosts {

	static final String SETTING = "HINATA_GIT_SELF_HOSTED_HOSTS";

	/** The public hosts, whose fixed API bases are used instead. */
	private static final Set<String> CLOUD_HOSTS = Set.of("github.com", "gitlab.com", "bitbucket.org");

	private static final Set<String> PROVIDERS = Set.of("gitlab", "github");

	private static final String NAME = "[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+(:[0-9]{1,5})?";

	/** An entry's host: a name with an optional port, or {@code *.} and a domain. */
	private static final Pattern HOST = Pattern.compile("(\\*\\.)?" + NAME);

	/** A host asked about: a plain name, so a stray character can never point a request elsewhere. */
	private static final Pattern CANDIDATE = Pattern.compile(NAME);

	private record Entry(String provider, String host) {

		boolean matches(String candidate) {
			if (!host.startsWith("*.")) {
				return host.equals(candidate);
			}
			// A wildcard covers the subdomains of its domain on the default port only.
			return candidate.indexOf(':') < 0 && candidate.endsWith(host.substring(1));
		}
	}

	private final List<Entry> entries;

	@Autowired
	public SelfHostedGitHosts(HinataProperties properties) {
		this(properties.getGitIntegration().getSelfHostedHosts());
	}

	SelfHostedGitHosts(List<String> raw) {
		List<Entry> parsed = new ArrayList<>();
		for (String value : raw == null ? List.<String>of() : raw) {
			if (value != null && !value.isBlank()) {
				parsed.add(parse(value));
			}
		}
		this.entries = List.copyOf(parsed);
	}

	/** The provider the operator named for {@code host} (lower-case, with its port if any). */
	public Optional<String> providerFor(String host) {
		if (host == null || !CANDIDATE.matcher(host).matches()) {
			return Optional.empty();
		}
		return entries.stream().filter(entry -> entry.matches(host)).map(Entry::provider).findFirst();
	}

	/** The REST API base of a self-hosted server of {@code provider} at {@code host}. */
	static String apiBase(String provider, String host) {
		return switch (provider) {
			case "gitlab" -> "https://" + host + "/api/v4";
			case "github" -> "https://" + host + "/api/v3";
			default -> throw new IllegalArgumentException("no self-hosted API for " + provider);
		};
	}

	private static Entry parse(String value) {
		int equals = value.indexOf('=');
		if (equals < 0) {
			throw invalid(value, "expected provider=host");
		}
		String provider = value.substring(0, equals).trim().toLowerCase(Locale.ROOT);
		String host = value.substring(equals + 1).trim().toLowerCase(Locale.ROOT);
		if (!PROVIDERS.contains(provider)) {
			throw invalid(value, "the provider must be gitlab or github");
		}
		if (!HOST.matcher(host).matches()) {
			throw invalid(value, "the host must be a name such as git.example.org, with an optional port");
		}
		String bare = host.startsWith("*.") ? host.substring(2) : host;
		if (CLOUD_HOSTS.contains(bare.replaceFirst(":[0-9]+$", ""))) {
			throw invalid(value, "github.com, gitlab.com and bitbucket.org need no entry");
		}
		return new Entry(provider, host);
	}

	private static IllegalStateException invalid(String value, String reason) {
		return new IllegalStateException(SETTING + ": \"" + value.trim() + "\" is not valid, " + reason);
	}
}
