package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.notification.GatewayService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/**
 * What the native sign-in and linking from inside an account both check before they trust an ID
 * token from Apple's or Google's own sheet: that this server offers the provider, that the nonce
 * is one it issued for it and still unused, and that Connect accepts the token for exactly that
 * nonce and that provider.
 */
@Component
public class SocialVerification {

	/** The providers this server knows; any other is not found, not refused. */
	public static final Set<String> PROVIDERS = Set.of(SocialAvailability.APPLE, SocialAvailability.GOOGLE);

	private final SocialAvailability availability;
	private final GatewayService connect;
	private final SocialGateway socialGateway;
	private final SocialNonces nonces;

	public SocialVerification(SocialAvailability availability, GatewayService connect, SocialGateway socialGateway,
			SocialNonces nonces) {
		this.availability = availability;
		this.connect = connect;
		this.socialGateway = socialGateway;
		this.nonces = nonces;
	}

	/**
	 * Refuses [provider] unless this server offers it now: 404 for a provider it does not know,
	 * 409 {@code error.social.notOffered} for one switched off or not offered by Connect.
	 */
	public void requireOffered(String provider) {
		if (!PROVIDERS.contains(provider)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "error.sso.unknownProvider");
		}
		if (connect.credentials().isEmpty() || !availability.isOffered(provider)) {
			throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.notOffered", Map.of("provider", provider));
		}
	}

	/**
	 * The profile Connect checked [idToken] into, for [provider] and no other, after [nonce] was
	 * used up. Apple's token comes with its [authorizationCode]; Google's needs none.
	 *
	 * @throws ApiException 400 for a missing code or a nonce this server did not issue for
	 *         [provider], used or expired; 401 or 503 as {@link #gatewayRefusal} says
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
			profile = socialGateway.verify(provider, idToken, nonce, authorizationCode, name);
		} catch (SocialGatewayException ex) {
			throw gatewayRefusal(ex);
		}
		if (!provider.equals(profile.provider())) {
			throw ApiException.refusal(HttpStatus.UNAUTHORIZED, "error.social.failed", Map.of("reason", "provider"));
		}
		return profile;
	}

	/** Connect's refusal as the app reads it: unreachable, or refused with Connect's reason. */
	public static ApiException gatewayRefusal(SocialGatewayException ex) {
		if (SocialGatewayException.UNAVAILABLE.equals(ex.code())) {
			return ApiException.refusal(HttpStatus.SERVICE_UNAVAILABLE, "error.social.unavailable");
		}
		return ApiException.refusal(HttpStatus.UNAUTHORIZED, "error.social.failed", Map.of("reason", ex.code()));
	}
}
