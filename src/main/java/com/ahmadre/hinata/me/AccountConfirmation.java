package com.ahmadre.hinata.me;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.user.User;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;

/**
 * A fresh confirmation for a step that gives a session more than it had: binding a new way into the
 * account (HP-24) or moving its address (HP-69). Whoever holds only a session, a stolen bearer
 * token, must not get through.
 *
 * <p>The password confirms, when the account has one. Without a password, a code from the
 * authenticator or a recovery code, but only for an authenticator that was already there when the
 * calling session began: one set up from the stolen session itself proves nothing. An account with
 * neither cannot confirm and sets a password first, through its own mailbox.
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
		LINK("error.social.confirmationRequired", "error.social.confirmationUnavailable"),
		EMAIL_CHANGE("error.me.confirmationRequired", "error.me.confirmationUnavailable");

		private final String required;
		private final String unavailable;

		Step(String required, String unavailable) {
			this.required = required;
			this.unavailable = unavailable;
		}
	}

	/** What the caller sent, and the session its token belongs to. */
	public record Confirmation(String password, String totpCode, String sessionId) {
	}

	private final PasswordEncoder passwordEncoder;
	private final TotpService totp;
	private final RecoveryCodeService recoveryCodes;
	private final RefreshSessionRepository sessions;
	private final ConfirmationAttempts attempts;

	AccountConfirmation(PasswordEncoder passwordEncoder, TotpService totp, RecoveryCodeService recoveryCodes,
			RefreshSessionRepository sessions, ConfirmationAttempts attempts) {
		this.passwordEncoder = passwordEncoder;
		this.totp = totp;
		this.recoveryCodes = recoveryCodes;
		this.sessions = sessions;
		this.attempts = attempts;
	}

	/**
	 * Refuses before anything is spent when the request cannot be confirmed: the account has no
	 * password and no earlier authenticator (409), or the request names neither (400, with the
	 * method the account confirms with), or the account is locked after wrong tries (429).
	 */
	public void requireOffered(User user, Confirmation confirmation, Step step) {
		String method = method(user, confirmation);
		if (method == null) {
			throw ApiException.refusal(HttpStatus.CONFLICT, step.unavailable);
		}
		String given = method.equals("password") ? confirmation.password() : confirmation.totpCode();
		if (isBlank(given)) {
			throw ApiException.refusal(HttpStatus.BAD_REQUEST, step.required,
					Map.of("methods", method));
		}
		attempts.assertNotBlocked(scope(user), user.getId());
	}

	/**
	 * Whether the confirmation holds, counting a wrong one towards the lock. A recovery code that
	 * confirms is spent. Call {@link #requireOffered} first.
	 */
	public boolean verify(User user, Confirmation confirmation) {
		return attempts.check(scope(user), user.getId(), () -> user.hasPassword()
				? !isBlank(confirmation.password())
						&& passwordEncoder.matches(confirmation.password(), user.getPasswordHash())
				: !isBlank(confirmation.totpCode()) && (totp.verify(user.getTotpSecret(), confirmation.totpCode())
						|| recoveryCodes.consume(user, confirmation.totpCode())));
	}

	/**
	 * What confirms for this account: "password", "totp" or null. The password, when there is one,
	 * so an authenticator set up from the session cannot stand in for it.
	 */
	private String method(User user, Confirmation confirmation) {
		if (user.hasPassword()) {
			return "password";
		}
		if (!user.isTotpEnabled() || user.getTotpEnabledAt() == null || confirmation.sessionId() == null) {
			return null;
		}
		Instant began = sessions.findById(confirmation.sessionId())
				.filter(session -> session.getUserId().equals(user.getId()))
				.map(RefreshSession::getCreatedAt)
				.orElse(null);
		return began != null && user.getTotpEnabledAt().isBefore(began) ? "totp" : null;
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

	/** The password and the codes count apart, so one cannot clear the other's wrong answers. */
	private static ConfirmationAttempts.Scope scope(User user) {
		return user.hasPassword() ? ConfirmationAttempts.Scope.ACCOUNT : ConfirmationAttempts.Scope.ACCOUNT_CODE;
	}
}
