package com.ahmadre.hinata.me;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.auth.social.AppleTokens;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.common.Languages;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectService;
import com.ahmadre.hinata.team.Team;
import com.ahmadre.hinata.team.TeamRepository;
import com.ahmadre.hinata.user.ProfileChange;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.user.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;

import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Business logic behind the self-service {@code /me} surface: profile edits,
 * double-opt-in email change, password reset, TOTP 2FA, session revocation,
 * notification preferences, and the GDPR data-export / erasure flows.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MeService {

	private static final SecureRandom RANDOM = new SecureRandom();
	private static final String ISSUER = "hinata";

	private final UserRepository users;
	private final AppleTokens appleTokens;
	private final UserService userService;
	private final PasswordEncoder passwordEncoder;
	private final SessionService sessions;
	private final TotpService totp;
	private final RecoveryCodeService recoveryCodes;
	private final AccountMailService accountMail;
	private final HinataProperties properties;
	private final TeamRepository teams;
	private final ProjectService projects;
	private final com.ahmadre.hinata.notification.NotificationService notifications;
	private final com.ahmadre.hinata.notification.GatewayService gateway;
	private final AuditService audit;
	private final com.ahmadre.hinata.auth.TokenService tokens;
	private final com.ahmadre.hinata.auth.PasswordResetService passwordResetService;
	private final com.ahmadre.hinata.common.UserWords words;
	private final com.ahmadre.hinata.notification.NotificationDays notificationDays;
	/** The modules holding personal data of their own; see {@link PersonalDataExport}. */
	private final List<PersonalDataExport> personalData;
	private final AccountConfirmation confirmations;
	private final ConfirmationAttempts confirmationAttempts;
	private final org.springframework.data.mongodb.core.MongoTemplate mongo;

	/** How long the e-mailed data-export download link stays valid. */
	private static final long EXPORT_TOKEN_TTL_SECONDS = 72 * 3600L;

	// --- Profile --------------------------------------------------------------

	/**
	 * Patching a profile lives in {@code user}, where the user does — this is
	 * the account-self-service door to it.
	 */
	public User updateProfile(User user, ProfileChange change) {
		return userService.updateProfile(user, change);
	}

	/**
	 * Locales we ship translations for; anything else is ignored on auto-sync.
	 * The list itself is {@link Languages#SUPPORTED}, which is also what the two
	 * request validators are pinned to — a tenth language accepted by them and
	 * silently dropped here is exactly the bug that list exists to prevent.
	 */
	private static final Set<String> SUPPORTED_LOCALES = Set.copyOf(Languages.SUPPORTED);

	/**
	 * Reconciles the stored {@link User#getLocale() locale} with the language the
	 * client is actually using ({@code requestLang}, from the request's
	 * {@code Accept-Language}). E-mails and push notifications are produced
	 * asynchronously with no request context, so they localize purely from
	 * {@code User.locale}; if a user runs the app in German but their account was
	 * created with the {@code "en"} sign-up default, they'd keep getting English
	 * notifications despite a German UI. The app sends its effective language on
	 * every request (and re-fetches the account on each start-up), so syncing here
	 * self-heals such accounts. A no-op when unchanged, unsupported, or null.
	 */
	public User syncLocale(User user, String requestLang) {
		if (requestLang == null) return user;
		String lang = requestLang.toLowerCase(Locale.ROOT);
		if (!SUPPORTED_LOCALES.contains(lang) || lang.equals(user.getLocale())) {
			return user;
		}
		user.setLocale(lang);
		return users.save(user);
	}

	// --- Email change (double opt-in) ----------------------------------------

	/**
	 * Starts moving the account's address to [newEmail], confirmed with what the account already has
	 * (HP-69): a session alone must not move the address a password reset goes to. Confirmed before
	 * anything about [newEmail] is said, so a session cannot probe which addresses are taken.
	 */
	public void requestEmailChange(User user, String newEmail, AccountConfirmation.Confirmation confirmation) {
		if (user.isSso()) {
			throw ApiException.badRequest("error.me.emailManagedByProvider");
		}
		String normalized = newEmail.trim().toLowerCase(Locale.ROOT);
		// The caller knows its own address: refused before a recovery code could be spent on it.
		if (normalized.equalsIgnoreCase(user.getEmail())) {
			throw ApiException.badRequest("error.me.emailUnchanged");
		}
		confirmations.requireOffered(user, confirmation, AccountConfirmation.Step.EMAIL_CHANGE);
		if (!confirmations.verify(user, confirmation, AccountConfirmation.Step.EMAIL_CHANGE)) {
			audit.event(AuditAction.EMAIL_CHANGE_REFUSED).actor(user)
					.meta("reason", "confirmationFailed").log();
			throw ApiException.refusal(HttpStatus.FORBIDDEN,
					confirmations.confirmsWithSignIn(user, confirmation, AccountConfirmation.Step.EMAIL_CHANGE)
							? "error.me.socialConfirmationFailed"
							: "error.me.confirmationFailed");
		}
		// Only now, so a session cannot ask which addresses are taken. A recovery code that
		// confirmed is spent even when the address turns out to be taken.
		if (users.existsByEmailIgnoreCase(normalized)) {
			throw ApiException.conflict("error.user.emailInUse");
		}
		String secret = randomToken();
		user.setPendingEmail(normalized);
		user.setEmailChangeTokenHash(passwordEncoder.encode(secret));
		user.setEmailChangeExpiresAt(Instant.now().plusSeconds(24L * 3600));
		write(user, new Update().set("pendingEmail", user.getPendingEmail())
				.set("emailChangeTokenHash", user.getEmailChangeTokenHash())
				.set("emailChangeExpiresAt", user.getEmailChangeExpiresAt()));

		String confirmUrl = apiBase() + "/api/v1/me/email-change/confirm?token="
				+ user.getId() + "." + secret;
		accountMail.sendEmailChangeVerification(user, normalized, confirmUrl);
		audit.event(AuditAction.EMAIL_CHANGE_REQUESTED).actor(user)
				.meta("newEmail", normalized).log();
	}

	/** Confirms a pending email change from the link token. Returns the user. */
	public User confirmEmailChange(String token) {
		User user = resolveToken(token, User::getEmailChangeTokenHash,
				User::getEmailChangeExpiresAt, "error.me.emailChangeInvalid");
		if (user.getPendingEmail() == null) {
			throw ApiException.badRequest("error.me.emailChangeInvalid");
		}
		if (users.existsByEmailIgnoreCase(user.getPendingEmail())) {
			throw ApiException.conflict("error.user.emailInUse");
		}
		user.setEmail(user.getPendingEmail());
		user.setEmailChangedAt(Instant.now());
		user.setPendingEmail(null);
		user.setEmailVerified(true);
		user.setEmailChangeTokenHash(null);
		user.setEmailChangeExpiresAt(null);
		users.save(user);
		sessions.revokeAll(user.getId());
		notifications.notifySecurityAlert(user,
				words.of(user, "notify.security.emailChanged.title"),
				words.of(user, "notify.security.emailChanged.body"));
		audit.event(AuditAction.EMAIL_CHANGED).actor(user).meta("email", user.getEmail()).log();
		return user;
	}

	// --- Password reset -------------------------------------------------------

	public void sendPasswordReset(User user) {
		// Shared with the public forgot-password flow (mints token + emails the
		// in-app reset deep link; no backend form). SSO accounts are rejected there.
		passwordResetService.sendFor(user);
	}

	public void confirmPasswordReset(String token, String newPassword) {
		User user = resolveToken(token, User::getPasswordResetTokenHash,
				User::getPasswordResetExpiresAt, "error.me.passwordResetInvalid");
		userService.validatePassword(newPassword);
		user.setPasswordHash(passwordEncoder.encode(newPassword));
		user.setPasswordChangedAt(Instant.now());
		user.setPasswordResetTokenHash(null);
		user.setPasswordResetExpiresAt(null);
		users.save(user);
		sessions.revokeAll(user.getId());
		notifications.notifySecurityAlert(user,
				words.of(user, "notify.security.passwordReset.title"),
				words.of(user, "notify.security.passwordReset.body"));
		audit.event(AuditAction.PASSWORD_RESET_COMPLETED).actor(user).log();
	}

	// --- Sessions -------------------------------------------------------------

	public Page<RefreshSession> sessions(String userId, Pageable pageable) {
		return sessions.list(userId, pageable);
	}

	public void revokeSession(String userId, String sessionId, String currentSessionId) {
		if (sessionId.equals(currentSessionId)) {
			throw ApiException.badRequest("error.me.cannotRevokeCurrentSession");
		}
		sessions.revoke(userId, sessionId);
		audit.event(AuditAction.SESSION_REVOKED).actor(userId, null).meta("scope", "single").log();
	}

	public void revokeOtherSessions(String userId, String currentSessionId) {
		sessions.revokeOthers(userId, currentSessionId);
		audit.event(AuditAction.SESSION_REVOKED).actor(userId, null).meta("scope", "others").log();
	}

	// --- Notification preferences --------------------------------------------

	public NotificationPreferences notificationPreferences(User user) {
		NotificationPreferences prefs = user.getNotificationPreferences();
		// Sanitize on read so events added after the prefs were last saved (e.g.
		// "ingest") surface with their defaults instead of being silently absent.
		NotificationPreferences sanitized = (prefs == null ? NotificationPreferences.defaults() : prefs).sanitized();
		notificationDays.describeDefaults(user, sanitized);
		return sanitized;
	}

	public NotificationPreferences saveNotificationPreferences(User user, NotificationPreferences incoming) {
		NotificationPreferences sanitized = incoming.sanitized();
		user.setNotificationPreferences(sanitized);
		users.save(user);
		notificationDays.describeDefaults(user, sanitized);
		return sanitized;
	}

	// --- Two-factor (TOTP) ----------------------------------------------------

	public record TotpSetup(String secret, String otpauthUri) {
	}

	public TotpSetup beginTotpSetup(User user) {
		if (user.isTotpEnabled()) {
			throw ApiException.badRequest("error.me.twoFactorAlreadyEnabled");
		}
		String secret = totp.newSecret();
		user.setTotpPendingSecret(secret);
		users.save(user);
		return new TotpSetup(secret, totp.otpauthUri(ISSUER, user.getEmail(), secret));
	}

	/** Verifies the first code, enables 2FA, and returns the one-time recovery codes. */
	public List<String> verifyTotpSetup(User user, String code) {
		String pending = user.getTotpPendingSecret();
		if (pending == null) {
			throw ApiException.badRequest("error.me.twoFactorNoPendingSetup");
		}
		if (!totp.verify(pending, code)) {
			throw ApiException.badRequest("error.me.twoFactorInvalidCode");
		}
		List<String> plain = totp.newRecoveryCodes();
		user.setTotpSecret(pending);
		user.setTotpPendingSecret(null);
		user.setTotpEnabled(true);
		user.setTotpEnabledAt(Instant.now());
		user.setRecoveryCodeHashes(recoveryCodes.hashAll(plain));
		users.save(user);
		notifications.notifySecurityAlert(user,
				words.of(user, "notify.security.twoFactorEnabled.title"),
				words.of(user, "notify.security.twoFactorEnabled.body"));
		audit.event(AuditAction.TWO_FACTOR_ENABLED).actor(user).log();
		return plain;
	}

	public List<String> regenerateRecoveryCodes(User user, String code) {
		requireEnabled(user);
		requireSecondFactor(user, code);
		List<String> plain = totp.newRecoveryCodes();
		user.setRecoveryCodeHashes(recoveryCodes.hashAll(plain));
		write(user, new Update().set("recoveryCodeHashes", user.getRecoveryCodeHashes()));
		audit.event(AuditAction.RECOVERY_CODES_REGENERATED).actor(user).log();
		return plain;
	}

	/** A code from the authenticator or a recovery code, each try counted towards the lock. */
	private void requireSecondFactor(User user, String code) {
		if (!confirmationAttempts.check(ConfirmationAttempts.Scope.ACCOUNT_CODE, user.getId(),
				() -> totp.verify(user.getTotpSecret(), code) || recoveryCodes.consume(user, code))) {
			throw ApiException.badRequest("error.me.twoFactorInvalidCode");
		}
	}

	public void disableTotp(User user, String code) {
		requireEnabled(user);
		requireSecondFactor(user, code);
		user.setTotpEnabled(false);
		user.setTotpSecret(null);
		user.setTotpPendingSecret(null);
		user.setTotpEnabledAt(null);
		user.getRecoveryCodeHashes().clear();
		write(user, new Update().set("totpEnabled", false).unset("totpSecret").unset("totpPendingSecret")
				.unset("totpEnabledAt").set("recoveryCodeHashes", user.getRecoveryCodeHashes()));
		notifications.notifySecurityAlert(user,
				words.of(user, "notify.security.twoFactorDisabled.title"),
				words.of(user, "notify.security.twoFactorDisabled.body"));
		audit.event(AuditAction.TWO_FACTOR_DISABLED).actor(user).log();
	}

	/**
	 * Writes only [update] to the account. After a confirmation a full save would put back what a
	 * parallel request changed meanwhile: a recovery code it spent, or a password it reset.
	 */
	private void write(User user, Update update) {
		user.setUpdatedAt(Instant.now());
		mongo.updateFirst(Query.query(Criteria.where("_id").is(user.getId())),
				update.set("updatedAt", user.getUpdatedAt()), User.class);
	}

	// --- Access overview ------------------------------------------------------

	public List<Team> teamsOf(String userId) {
		return teams.findByMembersUserId(userId);
	}

	public List<Project> projectsOf(User user) {
		return projects.visibleTo(user);
	}

	/** The role label a user holds in a project (Lead / Member / Viewer). */
	public String projectRole(Project project, String userId) {
		if (project.getLeadIds() != null && project.getLeadIds().contains(userId)) return "Lead";
		if (project.getMemberIds() != null && project.getMemberIds().contains(userId)) return "Member";
		return "Viewer";
	}

	// --- GDPR -----------------------------------------------------------------

	/** Compiles a machine-readable export of the user's own data (Art. 15). */
	public Map<String, Object> exportData(User user) {
		Map<String, Object> out = new LinkedHashMap<>();
		Map<String, Object> profile = new LinkedHashMap<>();
		profile.put("id", user.getId());
		profile.put("displayName", user.getDisplayName());
		profile.put("username", user.getUsername());
		profile.put("email", user.getEmail());
		profile.put("title", user.getTitle());
		profile.put("pronouns", user.getPronouns());
		profile.put("locale", user.getLocale());
		profile.put("timezone", user.getTimezone());
		profile.put("origin", user.getOrigin().name());
		profile.put("ssoLink", ssoLink(user));
		profile.put("socialLinks", user.getSocialLinks().stream().map(link -> {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("provider", link.provider());
			entry.put("issuer", link.issuer());
			entry.put("subject", link.subject());
			entry.put("linkedAt", link.linkedAt());
			return entry;
		}).toList());
		profile.put("passwordSet", user.hasPassword());
		// Which Apple grants this server holds for the account; the sealed token stays out.
		profile.put("appleGrants", appleTokens.held(user.getId()));
		profile.put("roles", user.getRoles().stream().map(Enum::name).sorted().toList());
		profile.put("createdAt", user.getCreatedAt());
		out.put("profile", profile);
		out.put("notificationPreferences", notificationPreferences(user));
		out.put("tint", TintPreferences.resolve(user.getTint()));
		out.put("sessions", sessions.list(user.getId()).stream().map(s -> Map.of(
				"kind", s.getKind().name(), "os", String.valueOf(s.getOs()),
				"client", String.valueOf(s.getClient()), "location", String.valueOf(s.getLocation()),
				"lastActive", String.valueOf(s.getLastActiveAt()))).toList());
		out.put("teams", teamsOf(user.getId()).stream()
				.map(t -> Map.of("key", t.getKey(), "name", t.getName())).toList());
		out.put("projects", projectsOf(user).stream()
				.map(p -> Map.of("key", p.getKey(), "name", p.getName(),
						"role", projectRole(p, user.getId()))).toList());
		personalData.forEach(module -> out.put(module.key(), module.data(user)));
		out.put("generatedAt", Instant.now());
		return out;
	}

	/** The identity at an SSO provider the account is bound to (HIN-179), or null. */
	private static Map<String, Object> ssoLink(User user) {
		com.ahmadre.hinata.user.SsoLink link = user.getSsoLink();
		if (link == null) {
			return null;
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("provider", link.provider());
		out.put("issuer", link.issuer());
		out.put("subject", link.subject());
		out.put("linkedAt", link.linkedAt());
		return out;
	}

	@Async
	public void requestDataReport(User user) {
		// The e-mail links to GET /me/export.pdf, which renders the full personal
		// data report (Art. 15) as a PDF on demand. The link carries a short-lived,
		// signed download token so the browser can fetch it without an interactive
		// session — replacing the old link to the bearer-only JSON endpoint, which
		// browsers could not authenticate and so downloaded an empty file.
		String token = tokens.issueDownloadToken(user,
				com.ahmadre.hinata.auth.TokenService.PURPOSE_DATA_EXPORT, EXPORT_TOKEN_TTL_SECONDS);
		String downloadUrl = apiBase() + "/api/v1/me/export.pdf?token="
				+ java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8);
		accountMail.sendDataReportReady(user, downloadUrl);
		audit.event(AuditAction.DATA_EXPORT_REQUESTED).actor(user).log();
		log.info("Data report prepared for user {}", user.getId());
	}

	/** Erases the account (Art. 17). Guards the last-active-admin invariant. */
	public void deleteAccount(User user) {
		if (user.isAdmin()
				&& users.countByRolesContainingAndActiveIsTrueAndIdNot(Role.ADMIN, user.getId()) == 0) {
			throw ApiException.conflict("error.user.cannotDeleteLastAdmin");
		}
		userService.requireAnotherActiveHolderOfEachRole(user);
		sessions.revokeAll(user.getId());
		// Mail the user before their account (and its notifications) are removed.
		notifications.notifyAccountDeleted(user);
		audit.event(AuditAction.ACCOUNT_DELETED).actor(user)
				.meta("self", "true").meta("email", user.getEmail()).log();
		userService.delete(user);
	}

	// --- helpers --------------------------------------------------------------

	private void requireEnabled(User user) {
		if (!user.isTotpEnabled()) {
			throw ApiException.badRequest("error.me.twoFactorNotEnabled");
		}
	}

	private interface HashGetter {
		String hash(User user);
	}

	private interface ExpiryGetter {
		Instant expiry(User user);
	}

	/** token = "{userId}.{secret}"; matches the stored hash + expiry. */
	private User resolveToken(String token, HashGetter hash, ExpiryGetter expiry, String errorKey) {
		if (token == null || !token.contains(".")) {
			throw ApiException.badRequest(errorKey);
		}
		int dot = token.indexOf('.');
		String userId = token.substring(0, dot);
		String secret = token.substring(dot + 1);
		User user = users.findById(userId).orElseThrow(() -> ApiException.badRequest(errorKey));
		String storedHash = hash.hash(user);
		Instant expiresAt = expiry.expiry(user);
		if (storedHash == null || expiresAt == null || expiresAt.isBefore(Instant.now())
				|| !passwordEncoder.matches(secret, storedHash)) {
			throw ApiException.badRequest(errorKey);
		}
		return user;
	}

	private String randomToken() {
		byte[] bytes = new byte[32];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private String apiBase() {
		String base = properties.getBaseUrl();
		return base == null ? "" : base.replaceAll("/+$", "");
	}

}
