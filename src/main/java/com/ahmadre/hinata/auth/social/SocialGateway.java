package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.notification.GatewayService;
import com.ahmadre.hinata.notification.MailService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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

	/** How long one call to Connect may take. A sign-in that hangs is worse than one that fails. */
	static final Duration TIMEOUT = Duration.ofSeconds(5);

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
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
	private volatile Status status = Status.NONE;

	public SocialGateway(GatewayService gateway, SocialKeys keys, MailService mail) {
		this.gateway = gateway;
		this.keys = keys;
		this.mail = mail;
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

	/** Asks Connect again what it offers and keeps the answer; anything but an answer is {@link Status#NONE}. */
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
		} catch (SocialGatewayException ex) {
			fresh = Status.NONE;
		}
		status = fresh;
		return fresh;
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
					.timeout(TIMEOUT)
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
		if (code / 100 == 4 && error.startsWith("social_")) {
			if (code == 401) {
				log.warn("Connect refused this server's credentials on {}", path);
			}
			throw new SocialGatewayException(error.substring("social_".length()));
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
