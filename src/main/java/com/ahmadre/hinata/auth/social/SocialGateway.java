package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.notification.GatewayService;
import com.ahmadre.hinata.notification.MailService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The server's side of Connect's social sign-in endpoints. Connect talks to Apple and Google;
 * this server only redeems what Connect hands back, asks it to check an app's ID token, asks it
 * to revoke an Apple sign-in, and keeps what Connect last said it offers.
 *
 * <p>Every call carries the server's Connect credentials and its {@link SocialKeys pairwise key}.
 * Without an enrolment nothing is sent and every call fails with {@code unavailable}.
 */
@Service
public class SocialGateway {

	/**
	 * How long a status Connect gave stays good while Connect cannot be reached: long enough that
	 * a short outage does not hide the buttons or hold back relay mail, short enough that an offer
	 * Connect has withdrawn meanwhile does not linger.
	 */
	static final Duration STATUS_HOLDS = Duration.ofHours(1);

	private static final Logger log = LoggerFactory.getLogger(SocialGateway.class);
	private static final ObjectMapper JSON = new ObjectMapper()
			.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

	/**
	 * What Connect offers this server: sign-in with Apple, with Google (never without Apple), and
	 * whether mail to Apple's private relay addresses would arrive from this server's domain.
	 */
	public record Status(boolean apple, boolean google, boolean relaySender) {
		/** Nothing offered: not enrolled, not reachable, or a Connect from before social sign-in. */
		public static final Status NONE = new Status(false, false, false);
	}

	private final GatewayService gateway;
	private final SocialKeys keys;
	private final MailService mail;
	/** How long one call to Connect may take. A sign-in that hangs is worse than one that fails. */
	private final Duration timeout;
	private final HttpClient http;
	private volatile Status status = Status.NONE;
	/** When Connect last answered {@code /register/status}; null before the first answer. */
	private volatile Instant answeredAt;
	/** When a refusal last had the status asked again. */
	private volatile Instant askedAfterRefusal = Instant.EPOCH;
	/** After Connect refused this server on a sign-in, the status is asked again at most this often. */
	private final Duration askAfterRefusalAtMostEvery;

	public SocialGateway(GatewayService gateway, SocialKeys keys, MailService mail,
			@Value("${hinata.social.timeout:5s}") Duration timeout,
			@Value("${hinata.social.refusal-refresh:30s}") Duration askAfterRefusalAtMostEvery) {
		this.gateway = gateway;
		this.keys = keys;
		this.mail = mail;
		this.timeout = timeout;
		this.askAfterRefusalAtMostEvery = askAfterRefusalAtMostEvery;
		this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
	}

	/** How long one call to Connect may take. */
	Duration timeout() {
		return timeout;
	}

	/** Trades a one-time grant from the browser path for the profile. */
	public SocialProfile redeem(String grant) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("grant", grant);
		body.put("pairwiseKey", keys.pairwiseKey());
		return profile(post("/social/redeem", body));
	}

	/** Has Connect check an ID token the app got from Apple or Google itself. */
	public SocialProfile verify(String provider, String idToken, String nonce, String authorizationCode,
			String name) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("provider", provider);
		body.put("idToken", idToken);
		body.put("nonce", nonce);
		if (authorizationCode != null) {
			body.put("authorizationCode", authorizationCode);
		}
		if (name != null) {
			body.put("name", name);
		}
		body.put("pairwiseKey", keys.pairwiseKey());
		return profile(post("/social/verify", body));
	}

	/** Has Connect revoke an Apple sign-in with the sealed refresh token it handed out. */
	public void revoke(String appleRefreshToken) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("appleRefreshToken", appleRefreshToken);
		body.put("pairwiseKey", keys.pairwiseKey());
		post("/social/apple/revoke", body);
	}

	/** What Connect offered when last asked. */
	public Status status() {
		return status;
	}

	/**
	 * Asks Connect again what it offers and keeps the answer. Without an enrolment, or when Connect
	 * refuses, nothing is offered. When Connect cannot be reached, its last answer holds for
	 * {@link #STATUS_HOLDS}: one timeout must not take the buttons away for ten minutes.
	 */
	@Scheduled(fixedDelay = 10, initialDelay = 10, timeUnit = TimeUnit.MINUTES)
	public Status refresh() {
		Status fresh;
		try {
			JsonNode answer = post("/register/status", Map.of("senderDomain", senderDomain()));
			// Connect only sends people back to a verified domain: without one, nothing is offered.
			boolean apple = answer.path("domainVerified").asBoolean(false)
					&& answer.path("socialApple").asBoolean(false);
			fresh = new Status(apple, apple && answer.path("socialGoogle").asBoolean(false),
					answer.path("appleRelaySender").asBoolean(false));
			answeredAt = Instant.now();
		} catch (SocialGatewayException ex) {
			Instant last = answeredAt;
			boolean holds = SocialGatewayException.UNAVAILABLE.equals(ex.code()) && gateway.credentials().isPresent()
					&& last != null && last.plus(STATUS_HOLDS).isAfter(Instant.now());
			fresh = holds ? status : Status.NONE;
		}
		status = fresh;
		return fresh;
	}

	/**
	 * Connect refused this server on a sign-in: its credentials, or a domain no longer verified.
	 * What it offers is asked again, so the buttons go rather than fail for ten minutes.
	 */
	private void refusedByConnect() {
		Instant now = Instant.now();
		if (!askedAfterRefusal.plus(askAfterRefusalAtMostEvery).isAfter(now)) {
			askedAfterRefusal = now;
			refresh();
		}
	}

	@EventListener(ApplicationReadyEvent.class)
	void refreshOnStart() {
		refresh();
	}

	private String senderDomain() {
		String address = mail.senderAddress();
		int at = address == null ? -1 : address.lastIndexOf('@');
		return at < 0 ? "" : address.substring(at + 1).trim().toLowerCase(Locale.ROOT);
	}

	private JsonNode post(String path, Map<String, ?> body) {
		GatewayService.Credentials credentials = gateway.credentials()
				.orElseThrow(() -> new SocialGatewayException(SocialGatewayException.UNAVAILABLE));
		HttpResponse<String> response;
		try {
			HttpRequest request = HttpRequest.newBuilder(URI.create(gateway.baseUrl() + path))
					.timeout(timeout)
					.header("Content-Type", "application/json")
					.header("X-Server-Id", credentials.serverId())
					.header("X-Server-Secret", credentials.secret())
					.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
					.build();
			response = http.send(request, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new SocialGatewayException(SocialGatewayException.UNAVAILABLE);
		} catch (Exception ex) {
			log.warn("Connect {} not reachable: {}", path, ex.getClass().getSimpleName());
			throw new SocialGatewayException(SocialGatewayException.UNAVAILABLE);
		}
		int code = response.statusCode();
		if (code / 100 == 2) {
			return read(response.body());
		}
		String error = read(response.body()).path("error").asText("");
		if (code == 429) {
			// Connect's own limit for social calls, or its limit in front of every endpoint.
			throw new SocialGatewayException(SocialGatewayException.RATE_LIMITED);
		}
		if (code / 100 == 4 && error.startsWith("social_")) {
			String refusal = error.substring("social_".length());
			if (code == 401) {
				log.warn("Connect refused this server's credentials on {}", path);
				refusal = SocialGatewayException.UNAUTHORIZED;
			}
			if (!path.equals("/register/status") && (code == 401 || code == 403)) {
				refusedByConnect();
			}
			throw new SocialGatewayException(refusal);
		}
		if (code == 502 && error.equals("social_provider_error")) {
			throw new SocialGatewayException("provider_error");
		}
		log.warn("Connect {} answered {}", path, code);
		throw new SocialGatewayException(SocialGatewayException.UNAVAILABLE);
	}

	private static JsonNode read(String body) {
		if (body == null || body.isBlank()) {
			return JSON.missingNode();
		}
		try {
			return JSON.readTree(body);
		} catch (Exception ex) {
			return JSON.missingNode();
		}
	}

	private static SocialProfile profile(JsonNode node) {
		try {
			SocialProfile profile = JSON.treeToValue(node, SocialProfile.class);
			if (profile == null || profile.subject() == null || profile.subject().isBlank()
					|| profile.provider() == null || profile.issuer() == null) {
				throw new SocialGatewayException(SocialGatewayException.UNAVAILABLE);
			}
			return profile;
		} catch (SocialGatewayException ex) {
			throw ex;
		} catch (Exception ex) {
			throw new SocialGatewayException(SocialGatewayException.UNAVAILABLE);
		}
	}
}
