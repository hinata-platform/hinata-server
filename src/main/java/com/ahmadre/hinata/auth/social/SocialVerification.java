package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.notification.GatewayService;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the native sign-in and linking from inside an account both check before they trust an ID
 * token from Apple's or Google's own sheet: {@link #requireOffered} that this server offers the
 * provider, and {@link #checked} that the nonce is one it issued for it and still unused, and that
 * Connect accepts the token for exactly that nonce and that provider.
 */
@Component
public class SocialVerification {

	/** The providers this server knows; any other is not found, not refused. */
	public static final Set<String> PROVIDERS = Set.of(SocialAvailability.APPLE, SocialAvailability.GOOGLE);

	private final SocialAvailability availability;
	private final GatewayService connect;
	private final SocialGateway socialGateway;
	private final SocialNonces nonces;
	/** This server's origin, as the app that talks to it knows it: what each nonce is bound to. */
	private final String origin;

	public SocialVerification(SocialAvailability availability, GatewayService connect, SocialGateway socialGateway,
			SocialNonces nonces, HinataProperties properties) {
		this.availability = availability;
		this.connect = connect;
		this.socialGateway = socialGateway;
		this.nonces = nonces;
		this.origin = originOrNull(properties.getBaseUrl());
	}

	/** This server's origin: what nonces are bound to, and the {@code iss} of every way back into the app. */
	public String origin() {
		return origin;
	}

	/**
	 * What the ID token must carry for [nonce]: {@code base64url(SHA-256(nonce + "|" + origin))}
	 * without padding, where origin is this server's {@code scheme://host[:port]} as the app
	 * reaches it. The app computes it itself and hands it to Apple's or Google's sheet. A token
	 * another server had the app sign for that server's nonce therefore never fits here, even when
	 * that server relayed a nonce it got from this one.
	 */
	public String bound(String nonce) {
		if (origin == null) {
			// HINATA_BASE_URL names no host the app could have worked the origin out from.
			throw ApiException.refusal(HttpStatus.SERVICE_UNAVAILABLE, "error.social.unavailable");
		}
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest((nonce + "|" + origin).getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/** {@code scheme://host[:port]} of [baseUrl], lower case, without a default port or a path. */
	static String origin(String baseUrl) {
		URI uri = URI.create(baseUrl.trim());
		String scheme = uri.getScheme();
		String host = uri.getHost();
		if (scheme == null || host == null) {
			throw new IllegalArgumentException("not an absolute URL with a host");
		}
		scheme = scheme.toLowerCase(Locale.ROOT);
		int port = uri.getPort();
		boolean defaultPort = port < 0 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
		return scheme + "://" + host.toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
	}

	/**
	 * The origin, or null for a base URL without one (such as a host name with an underscore):
	 * the server still starts, and only the native sign-in with Apple or Google is refused.
	 */
	private static String originOrNull(String baseUrl) {
		try {
			return origin(baseUrl);
		} catch (RuntimeException ex) {
			LoggerFactory.getLogger(SocialVerification.class)
					.warn("HINATA_BASE_URL has no usable origin; native sign-in with Apple or Google is off");
			return null;
		}
	}

	/**
	 * Refuses [provider] unless this server offers it now: 404 for a provider it does not know,
	 * 409 {@code error.social.notOffered} for one switched off or not offered by Connect.
	 */
	public void requireOffered(String provider) {
		if (!PROVIDERS.contains(provider)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "error.sso.unknownProvider");
		}
		if (!isOffered(provider)) {
			throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.notOffered", Map.of("provider", provider));
		}
	}

	/** Whether this server is enrolled with Connect and offers [provider] now. */
	public boolean isOffered(String provider) {
		return connect.credentials().isPresent() && availability.isOffered(provider);
	}

	/**
	 * The profile Connect checked [idToken] into, for [provider] and no other, after [nonce] was
	 * used up. The token must carry the {@link #bound} form of [nonce]. Apple's token comes with its
	 * [authorizationCode]; Google's needs none.
	 *
	 * @throws ApiException 400 for a missing code or a nonce this server did not issue for
	 *         [provider], used or expired; otherwise as {@link #gatewayRefusal} says
	 */
	public SocialProfile checked(String provider, String idToken, String authorizationCode, String nonce,
			String name) {
		if (SocialAvailability.APPLE.equals(provider) && (authorizationCode == null || authorizationCode.isBlank())) {
			throw ApiException.badRequest("error.validationFailed");
		}
		if (!nonces.use(nonce, provider)) {
			throw ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.invalidNonce");
		}
		SocialProfile profile;
		try {
			profile = socialGateway.verify(provider, idToken, bound(nonce), authorizationCode, name);
		} catch (SocialGatewayException ex) {
			throw gatewayRefusal(ex);
		}
		if (!provider.equals(profile.provider())) {
			throw ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.failed", Map.of("reason", "provider"));
		}
		return profile;
	}

	/**
	 * Connect's refusal as the app reads it: 503 when Connect is down or does not serve this server,
	 * 429 when it asks to slow down, otherwise 400 with Connect's reason. Never 401: on a signed-in
	 * request the app takes a 401 for an expired session and sends the used nonce again.
	 */
	public static ApiException gatewayRefusal(SocialGatewayException ex) {
		if (ex.onConnectsSide()) {
			return ApiException.refusal(HttpStatus.SERVICE_UNAVAILABLE, "error.social.unavailable");
		}
		if ("provider_error".equals(ex.code())) {
			// Apple or Google did not answer Connect: nothing wrong with the token.
			return ApiException.refusal(HttpStatus.SERVICE_UNAVAILABLE, "error.social.unavailable");
		}
		if (SocialGatewayException.RATE_LIMITED.equals(ex.code())) {
			return ApiException.refusal(HttpStatus.TOO_MANY_REQUESTS, "error.social.unavailable");
		}
		return ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.failed", Map.of("reason", ex.code()));
	}
}
