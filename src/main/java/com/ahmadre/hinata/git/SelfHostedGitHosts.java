package com.ahmadre.hinata.git;

import com.ahmadre.hinata.config.HinataProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The self-hosted Git servers (GitLab, GitHub Enterprise) this instance may
 * call with a person's access token, as the operator lists them in
 * {@code HINATA_GIT_SELF_HOSTED_HOSTS}. Each entry names its provider, so the
 * API a token goes to is never guessed from a URL: {@code gitlab=git.example.org},
 * {@code github=ghe.example.org:8443} or {@code gitlab=*.example.org} for the
 * direct subdomains of one domain. The list is empty by default, which allows none.
 * It is read once at startup.
 */
@Component
public class SelfHostedGitHosts {

	static final String SETTING = "HINATA_GIT_SELF_HOSTED_HOSTS";

	/** The public service of each provider, whose fixed API base is used instead of an entry. */
	static final Map<String, String> CLOUD_HOSTS = Map.of(
			"github", "github.com",
			"gitlab", "gitlab.com",
			"bitbucket", "bitbucket.org");

	/** Longest host name DNS allows, plus room for a port. */
	private static final int MAX_HOST_LENGTH = 253 + 6;

	private static final List<String> PROVIDERS = List.of("gitlab", "github");

	private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";

	/** Possessive, so a long name is matched without one stack frame per label. */
	private static final String DOMAIN = LABEL + "(?:\\." + LABEL + ")++";

	/** A host asked about: a plain name with an optional port, so a stray character can never point a request elsewhere. */
	private static final Pattern CANDIDATE = Pattern.compile(DOMAIN + "(?::\\d{1,5})?");

	/** A wildcard entry's host: {@code *.} and a domain, without a port. */
	private static final Pattern WILDCARD = Pattern.compile("\\*\\." + DOMAIN);

	private record Entry(String provider, String host) {

		boolean wildcard() {
			return host.startsWith("*.");
		}

		boolean matches(String candidate) {
			if (!wildcard()) {
				return host.equals(candidate);
			}
			// One label in front of the domain, on the default port.
			String domain = host.substring(1);
			if (candidate.indexOf(':') >= 0 || !candidate.endsWith(domain)) {
				return false;
			}
			String label = candidate.substring(0, candidate.length() - domain.length());
			return !label.isEmpty() && label.indexOf('.') < 0;
		}
	}

	private final List<Entry> entries;

	@Autowired
	public SelfHostedGitHosts(HinataProperties properties) {
		this(properties.getGitIntegration().getSelfHostedHosts());
	}

	SelfHostedGitHosts(List<String> raw) {
		List<Entry> parsed = new ArrayList<>();
		Map<String, String> providerByHost = new HashMap<>();
		for (String value : raw == null ? List.<String>of() : raw) {
			if (value == null || value.isBlank()) {
				continue;
			}
			Entry entry = parse(value);
			String earlier = providerByHost.putIfAbsent(entry.host(), entry.provider());
			if (earlier != null && !earlier.equals(entry.provider())) {
				throw invalid(value, "the host is already listed for " + earlier);
			}
			parsed.add(entry);
		}
		// An exact host wins over a wildcard that also covers it.
		parsed.sort(Comparator.comparing(Entry::wildcard));
		this.entries = List.copyOf(parsed);
	}

	/** The provider the operator named for {@code host} (lower-case, with its port if any). */
	public Optional<String> providerFor(String host) {
		if (host == null || host.length() > MAX_HOST_LENGTH || !CANDIDATE.matcher(host).matches()) {
			return Optional.empty();
		}
		return entries.stream().filter(entry -> entry.matches(host)).map(Entry::provider).findFirst();
	}

	/** Whether {@code apiHost} is still listed for {@code provider}; a null host is the provider's public service. */
	public boolean isApproved(String provider, String apiHost) {
		return apiHost == null || provider != null && provider.equals(providerFor(apiHost).orElse(null));
	}

	/** Whether {@code host} is one of the public services or a name under one. */
	static boolean isCloudHost(String host) {
		String bare = host.replaceFirst(":\\d+$", "");
		return CLOUD_HOSTS.values().stream().anyMatch(cloud -> bare.equals(cloud) || bare.endsWith("." + cloud));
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
		boolean wildcard = host.startsWith("*.");
		boolean wellFormed = host.length() <= MAX_HOST_LENGTH
				&& (wildcard ? WILDCARD.matcher(host).matches() : CANDIDATE.matcher(host).matches());
		if (!wellFormed) {
			throw invalid(value, wildcard
					? "a wildcard is *. and a domain, without a port"
					: "the host must be a name such as git.example.org, with an optional port");
		}
		if (!validPort(host)) {
			throw invalid(value, "the port must be between 1 and 65535");
		}
		if (isCloudHost(wildcard ? host.substring(2) : host)) {
			throw invalid(value, "github.com, gitlab.com and bitbucket.org need no entry");
		}
		return new Entry(provider, host);
	}

	private static boolean validPort(String host) {
		int colon = host.indexOf(':');
		if (colon < 0) {
			return true;
		}
		int port = Integer.parseInt(host.substring(colon + 1));
		return port >= 1 && port <= 65535;
	}

	private static IllegalStateException invalid(String value, String reason) {
		return new IllegalStateException(SETTING + ": \"" + value.trim() + "\" is not valid, " + reason);
	}
}
