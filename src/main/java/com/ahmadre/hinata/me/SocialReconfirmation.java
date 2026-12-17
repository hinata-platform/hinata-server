package com.ahmadre.hinata.me;

import com.ahmadre.hinata.auth.social.AppleTokens;
import com.ahmadre.hinata.auth.social.SocialLinkCodes;
import com.ahmadre.hinata.auth.social.SocialProfile;
import com.ahmadre.hinata.auth.social.SocialVerification;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * A fresh sign-in with Apple or Google as the confirmation of an account that has neither a password
 * nor an earlier authenticator (HP-77): whoever holds only the session does not hold the Apple ID or
 * Google account behind it.
 *
 * <p>The proof is what the app's own sheet gave, with a nonce this server issued for it, or the code a
 * browser sign-in started with {@code link=1} came back with, redeemed with the verifier of its
 * challenge. Either is spent once. It confirms only when the subject it names is one this account is
 * linked to.
 */
@Component
class SocialReconfirmation {

	private final SocialVerification verification;
	private final SocialLinkCodes linkCodes;
	private final AppleTokens appleTokens;
	private final UserRepository users;

	SocialReconfirmation(SocialVerification verification, SocialLinkCodes linkCodes, AppleTokens appleTokens,
			UserRepository users) {
		this.verification = verification;
		this.linkCodes = linkCodes;
		this.appleTokens = appleTokens;
		this.users = users;
	}

	/**
	 * The providers [user] is linked to that this server offers now: the ones it can confirm with.
	 * None for an account a directory decides about: it does not come in through Apple or Google
	 * either.
	 */
	List<String> providers(User user) {
		if (user.isDirectoryBound()) {
			return List.of();
		}
		return user.socialProviders().stream().filter(verification::isOffered).toList();
	}

	/**
	 * Whether [proof] names a subject [user] is linked to. A grant Apple gave with it is kept for
	 * [user] when it does, as the newer one, and let go of when no account holds the subject.
	 *
	 * @throws ApiException as the native sign-in refuses a token or a nonce, or 400
	 *         {@code error.social.linkCodeInvalid} for a browser code that is unknown, used, expired or
	 *         not this verifier's; nothing counts towards the lock then
	 */
	boolean confirms(User user, AccountConfirmation.SocialProof proof) {
		SocialProfile profile = profile(proof);
		boolean linked = user.getSocialLinks().stream().anyMatch(link -> link.provider().equals(profile.provider())
				&& link.subject().equals(profile.subject()));
		if (linked) {
			appleTokens.keep(user.getId(), profile);
		} else if (users.findBySocialLink(profile.provider(), profile.subject()).isEmpty()) {
			appleTokens.discard(profile);
		}
		return linked;
	}

	private SocialProfile profile(AccountConfirmation.SocialProof proof) {
		if (proof.isNative()) {
			verification.requireOffered(proof.provider());
			return verification.checked(proof.provider(), proof.idToken(), proof.authorizationCode(), proof.nonce(),
					null);
		}
		SocialProfile profile = linkCodes.redeem(proof.code(), proof.verifier())
				.orElseThrow(() -> ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.linkCodeInvalid"));
		if (!verification.isOffered(profile.provider())) {
			// Switched off while the person was at Apple: the grant the code carried goes back.
			if (users.findBySocialLink(profile.provider(), profile.subject()).isEmpty()) {
				appleTokens.discard(profile);
			}
			verification.requireOffered(profile.provider());
		}
		return profile;
	}
}
