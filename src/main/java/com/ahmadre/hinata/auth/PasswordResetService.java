package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.common.UserWords;
import com.ahmadre.hinata.me.AccountMailService;
import com.ahmadre.hinata.me.ConfirmationAttempts;
import com.ahmadre.hinata.me.RecoveryCodeService;
import com.ahmadre.hinata.me.SessionService;
import com.ahmadre.hinata.me.TotpService;
import com.ahmadre.hinata.notification.GatewayService;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.user.UserService;
import com.mongodb.client.result.UpdateResult;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

/**
 * Mints one-time password-reset tokens and emails the in-app reset deep-link.
 * Shared by the authenticated self-service flow ({@code MeService}) and the
 * public forgot-password initiator ({@link PasswordResetController}). The reset
 * link opens the app's reset screen directly (see {@code ResetPasswordScreen});
 * no backend page is rendered.
 */
@Service
@RequiredArgsConstructor
public class PasswordResetService {

	private static final Duration TTL = Duration.ofMinutes(30);
	private static final SecureRandom RANDOM = new SecureRandom();

	private final UserRepository users;
	private final PasswordEncoder passwordEncoder;
	private final AccountMailService accountMail;
	private final GatewayService gateway;
	private final AuditService audit;
	private final AuthPolicy authPolicy;
	private final UserService userService;
	private final SessionService sessions;
	private final TotpService totp;
	private final RecoveryCodeService recoveryCodes;
	private final ConfirmationAttempts attempts;
	private final NotificationService notifications;
	private final UserWords words;
	private final MongoTemplate mongo;

	/**
	 * Public forgot-password entry point. Looks the user up by email and — only
	 * for a usable local account — sends a reset link. Always returns without
	 * signalling whether the address exists (anti-enumeration); the controller
	 * answers 202 regardless.
	 */
	public void requestByEmail(String email) {
		authPolicy.assertLocalAuthEnabled();
		if (email == null || email.isBlank()) return;
		users.findByEmailIgnoreCase(email.trim())
				.filter(u -> !u.isSso() && u.isActive() && u.isEmailVerified()
						// An account that came in with Apple or Google may set its first password
						// this way, as its owner reads the mail sent to it; not within a week of
						// moving the address, which a stolen session can do on its own.
						&& (u.getPasswordHash() != null
								|| (!u.getSocialLinks().isEmpty() && !u.emailChangedWithinAWeek(Instant.now())))
						// Silently, like every other refusal here: an address an administrator
						// just set is not yet a way into the account, by any route (HIN-129).
						&& !u.emailChangedByAdminWithinADay(Instant.now()))
				.ifPresent(this::sendFor);
	}

	/** Mints a fresh reset token for a known local user and emails the deep-link. */
	public void sendFor(User user) {
		if (user.isSso()) {
			throw ApiException.badRequest("error.me.passwordManagedByProvider");
		}
		String secret = randomToken();
		user.setPasswordResetTokenHash(passwordEncoder.encode(secret));
		user.setPasswordResetExpiresAt(Instant.now().plus(TTL));
		users.save(user);
		accountMail.sendPasswordReset(user,
				gateway.relayLink("/reset-password", user.getId() + "." + secret));
		audit.event(AuditAction.PASSWORD_RESET_REQUESTED).actor(user).log();
	}

	private static String randomToken() {
		byte[] bytes = new byte[32];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	/**
	 * Sets the new password from a reset link, for the app's reset screen and the plain web form
	 * alike, and ends every session. The link proves the mailbox only: an account with an
	 * authenticator gives its code (or a recovery code) too, checked before anything changes, so
	 * the mailbox alone neither replaces the password nor signs anyone out (HP-69). Without it
	 * 400 {@code error.me.passwordResetCodeRequired}; a wrong one 403
	 * {@code error.me.passwordResetCodeInvalid}, counted towards a lock of its own.
	 *
	 * @return the account with its new password
	 */
	public User complete(String token, String newPassword, String code) {
		authPolicy.assertLocalAuthEnabled();
		User user = resolve(token);
		if (user.isSso()) {
			throw ApiException.badRequest("error.me.passwordManagedByProvider");
		}
		userService.validatePassword(newPassword);
		if (user.isTotpEnabled()) {
			if (code == null || code.isBlank()) {
				throw ApiException.refusal(HttpStatus.BAD_REQUEST, "error.me.passwordResetCodeRequired");
			}
			// Its own counter: guessing here locks the reset, never the owner's sign-in.
			if (!attempts.check(ConfirmationAttempts.Scope.RESET, user.getId(),
					() -> totp.verify(user.getTotpSecret(), code.trim()) || recoveryCodes.consume(user, code.trim()))) {
				audit.event(AuditAction.MFA_FAILURE).actor(user).meta("via", "passwordReset").log();
				notifications.notifySecurityAlert(user,
						words.of(user, "notify.security.passwordResetCodeWrong.title"),
						words.of(user, "notify.security.passwordResetCodeWrong.body"));
				throw ApiException.refusal(HttpStatus.FORBIDDEN, "error.me.passwordResetCodeInvalid");
			}
		}
		// The link is spent by exactly one request: only the one that still finds its hash sets
		// the password.
		Instant now = Instant.now();
		UpdateResult spent = mongo.updateFirst(
				Query.query(Criteria.where("_id").is(user.getId())
						.and("passwordResetTokenHash").is(user.getPasswordResetTokenHash())),
				new Update().set("passwordHash", passwordEncoder.encode(newPassword)).set("passwordChangedAt", now)
						.set("updatedAt", now)
						.unset("passwordResetTokenHash").unset("passwordResetExpiresAt"),
				User.class);
		if (spent.getModifiedCount() == 0) {
			throw ApiException.badRequest("error.me.passwordResetInvalid");
		}
		User saved = users.findById(user.getId())
				.orElseThrow(() -> ApiException.badRequest("error.me.passwordResetInvalid"));
		sessions.revokeAll(saved.getId());
		notifications.notifySecurityAlert(saved,
				words.of(saved, "notify.security.passwordReset.title"),
				words.of(saved, "notify.security.passwordReset.body"));
		audit.event(AuditAction.PASSWORD_RESET_COMPLETED).actor(saved).log();
		return saved;
	}

	/** Resolves a {@code userId.secret} reset token to its user, or 400s. */
	private User resolve(String token) {
		int dot = token == null ? -1 : token.indexOf('.');
		if (dot <= 0) throw ApiException.badRequest("error.me.passwordResetInvalid");
		String id = token.substring(0, dot);
		String secret = token.substring(dot + 1);
		User user = users.findById(id)
				.orElseThrow(() -> ApiException.badRequest("error.me.passwordResetInvalid"));
		if (user.getPasswordResetTokenHash() == null || user.getPasswordResetExpiresAt() == null
				|| user.getPasswordResetExpiresAt().isBefore(Instant.now())
				|| !passwordEncoder.matches(secret, user.getPasswordResetTokenHash())) {
			throw ApiException.badRequest("error.me.passwordResetInvalid");
		}
		return user;
	}
}
