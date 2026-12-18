package com.ahmadre.hinata.me;

import com.ahmadre.hinata.auth.AuthPolicy;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.user.User;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A fresh confirmation for a step that gives a session more than it had: binding a new way into the
 * account (HP-24) or moving its address (HP-69). Whoever holds only a session, a stolen bearer
 * token, must not get through.
 *
 * <p>The password confirms, when the account has one and the server still lets people sign in with
 * a password (HP-78): with local sign-in off, a password left over from before proves nothing the
 * server would accept at its own door. Without a usable password, a code from the
 * authenticator or a recovery code, but only for an authenticator that was already there when the
 * calling session began: one set up from the stolen session itself proves nothing. An account with
 * neither confirms a step that allows it with a fresh sign-in with Apple or Google it is linked to
 * (HP-77): an address Apple relays may never get the mail that sets a password. Otherwise it cannot
 * confirm and sets a password first, through its own mailbox.
 *
 * <p>Each {@link Step} names its own refusals: a missing confirmation (400, before anything is
 * spent, with the method the account confirms with) and an account that cannot confirm (409); the
 * caller refuses a wrong one itself (403). Wrong confirmations count towards one lock per account,
 * shared by every step.
 */
@Component
public class AccountConfirmation {

	/** A step that asks for the confirmation, with the codes of its refusals. */
	public enum Step {
		LINK("error.social.confirmationRequired", "error.social.confirmationUnavailable", false),
		EMAIL_CHANGE("error.me.confirmationRequired", "error.me.confirmationUnavailable", true);

		private final String required;
		private final String unavailable;
		/** Whether a fresh sign-in with a linked provider confirms it. */
		private final boolean social;

		Step(String required, String unavailable, boolean social) {
			this.required = required;
			this.unavailable = unavailable;
			this.social = social;
		}
	}

	/**
	 * A fresh sign-in with Apple or Google: the token from the app's own sheet with the nonce it
	 * was issued for, or the code a browser sign-in started with {@code link=1} came back with and
	 * the verifier of its challenge.
	 */
	public record SocialProof(String provider, String idToken, String authorizationCode, String nonce, String code,
			String verifier) {

		boolean isNative() {
			return !isBlank(idToken);
		}

		boolean isGiven() {
			return isNative() ? !isBlank(provider) && !isBlank(nonce) : !isBlank(code) && !isBlank(verifier);
		}
	}

	/** What the caller sent, and the session its token belongs to. */
	public record Confirmation(String password, String totpCode, String sessionId, SocialProof social) {

		public Confirmation(String password, String totpCode, String sessionId) {
			this(password, totpCode, sessionId, null);
		}
	}

	private final PasswordEncoder passwordEncoder;
	private final TotpService totp;
	private final RecoveryCodeService recoveryCodes;
	private final RefreshSessionRepository sessions;
	private final ConfirmationAttempts attempts;
	private final SocialReconfirmation social;
	private final AuthPolicy authPolicy;

	AccountConfirmation(PasswordEncoder passwordEncoder, TotpService totp, RecoveryCodeService recoveryCodes,
			RefreshSessionRepository sessions, ConfirmationAttempts attempts, SocialReconfirmation social,
			AuthPolicy authPolicy) {
		this.social = social;
		this.authPolicy = authPolicy;
		this.passwordEncoder = passwordEncoder;
		this.totp = totp;
		this.recoveryCodes = recoveryCodes;
		this.sessions = sessions;
		this.attempts = attempts;
	}

	/**
	 * Refuses before anything is spent when the request cannot be confirmed: the account has no
	 * way to confirm [step] (409), or the request names none (400, with the method the account
	 * confirms with and, for "social", the providers it can use, comma-separated), or the account is locked after
	 * wrong tries (429).
	 *
	 * @return the method the account confirms [step] with: hand it to {@link #verify}, which checks
	 *         that one and no other, so nothing looked up in between can change it
	 */
	public String requireOffered(User user, Confirmation confirmation, Step step) {
		String method = method(user, confirmation, step);
		if (method == null) {
			throw ApiException.refusal(HttpStatus.CONFLICT, step.unavailable);
		}
		boolean given = switch (method) {
			case "password" -> !isBlank(confirmation.password());
			case "totp" -> !isBlank(confirmation.totpCode());
			default -> confirmation.social() != null && confirmation.social().isGiven();
		};
		if (!given) {
			Map<String, String> details = new HashMap<>();
			details.put("methods", method);
			if (method.equals("social")) {
				details.put("providers", String.join(",", social.providers(user)));
			}
			throw ApiException.refusal(HttpStatus.BAD_REQUEST, step.required, details);
		}
		attempts.assertNotBlocked(scope(method), user.getId());
		return method;
	}

	/**
	 * Whether the confirmation holds by [method], the one {@link #requireOffered} returned, counting
	 * a wrong one towards the lock. A recovery code that confirms is spent; so is a fresh sign-in,
	 * right or wrong.
	 */
	public boolean verify(User user, Confirmation confirmation, String method) {
		if (method.equals("social")) {
			// Resolved outside the count: a token Connect refuses, or a spent code, says nothing
			// about the account.
			boolean confirmed = confirmation.social() != null && confirmation.social().isGiven()
					&& social.confirms(user, confirmation.social());
			return attempts.check(scope(method), user.getId(), () -> confirmed);
		}
		return attempts.check(scope(method), user.getId(), () -> method.equals("password")
				? !isBlank(confirmation.password())
						&& passwordEncoder.matches(confirmation.password(), user.getPasswordHash())
				: !isBlank(confirmation.totpCode()) && (totp.verify(user.getTotpSecret(), confirmation.totpCode())
						|| recoveryCodes.consume(user, confirmation.totpCode())));
	}

	/**
	 * What confirms [step] for this account: "password", "totp", "social" or null. The password,
	 * when there is one and local sign-in is on, so an authenticator set up from the session cannot stand in for it; a
	 * fresh sign-in only for an account with no authenticator at all, so it stands in for neither:
	 * an authenticator set up from the session, or one the session cannot be dated against, still
	 * leaves the account unable to confirm.
	 */
	private String method(User user, Confirmation confirmation, Step step) {
		if (user.hasPassword() && authPolicy.localAuthEnabled()) {
			return "password";
		}
		if (earlierAuthenticator(user, confirmation)) {
			return "totp";
		}
		if (user.isTotpEnabled()) {
			return null;
		}
		List<String> providers = step.social ? social.providers(user) : List.of();
		return providers.isEmpty() ? null : "social";
	}

	/** Whether the account's authenticator was there before the calling session began. */
	private boolean earlierAuthenticator(User user, Confirmation confirmation) {
		if (!user.isTotpEnabled() || user.getTotpEnabledAt() == null || confirmation.sessionId() == null) {
			return false;
		}
		Instant began = sessions.findById(confirmation.sessionId())
				.filter(session -> session.getUserId().equals(user.getId()))
				.map(RefreshSession::getCreatedAt)
				.orElse(null);
		return began != null && user.getTotpEnabledAt().isBefore(began);
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

	/** The password and the codes count apart, so one cannot clear the other's wrong answers. */
	private static ConfirmationAttempts.Scope scope(String method) {
		return method.equals("password") ? ConfirmationAttempts.Scope.ACCOUNT : ConfirmationAttempts.Scope.ACCOUNT_CODE;
	}
}
