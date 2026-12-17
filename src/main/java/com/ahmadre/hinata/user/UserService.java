package com.ahmadre.hinata.user;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.content.ContentKind;
import com.ahmadre.hinata.content.ContentRef;
import com.ahmadre.hinata.me.TintPreferences;
import com.ahmadre.hinata.richtext.TextCheck;
import com.ahmadre.hinata.richtext.TextField;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

	/**
	 * Patches a profile. The one implementation behind both
	 * {@code PATCH /api/v1/me} and {@code PATCH /api/v1/users/me} — two
	 * hand-kept copies of these five assignments had already drifted apart over
	 * whether a display name is trimmed.
	 *
	 * <p>It lives here rather than in {@code me}, where the rest of the account
	 * self-service lives, because {@code me} already depends on this package and
	 * the reverse arrow would make neither readable on its own.
	 *
	 * <p>Every field absent from the change is left alone. The zone is
	 * normalized before anything is written: it is the only value that can be
	 * refused, and refusing it after four other fields had already been set on
	 * the caller's live user would leave that object half-changed for the rest
	 * of the request.
	 */
	public User updateProfile(User user, ProfileChange change) {
		String zone = change.timezone() == null ? null : UserZones.normalize(change.timezone());
		String displayName = change.displayName() == null ? null : change.displayName().trim();
		String title = change.title() == null ? null : change.title().trim();
		String pronouns = change.pronouns() == null ? null : Pronouns.sanitize(change.pronouns());
		// Judged before anything is set on the live user, for the same reason as the zone (HIN-176).
		TextCheck.Verdicts texts = textCheck.require(
				TextCheck.Entry.ifChanged(TextField.DISPLAY_NAME, displayName, user.getDisplayName()),
				TextCheck.Entry.ifChanged(TextField.POSITION, title, user.getTitle()),
				TextCheck.Entry.ifChanged(TextField.PRONOUNS, pronouns, user.getPronouns()));
		// Targeted $sets, not a save of the whole document: a slider writes the
		// tint often, the app writes the time zone and the locale on every start,
		// and a full save would carry whatever this request loaded a moment ago
		// over whichever of them landed in between.
		Update update = new Update();
		if (displayName != null) {
			user.setDisplayName(displayName);
			update.set("displayName", user.getDisplayName());
		}
		if (title != null) {
			user.setTitle(title);
			update.set("title", user.getTitle());
		}
		if (pronouns != null) {
			user.setPronouns(pronouns);
			update.set("pronouns", user.getPronouns());
		}
		// Words moderation removed and the person wrote anew show again (HIN-169).
		if (change.displayName() != null || change.title() != null || change.pronouns() != null) {
			PersonContentSurface.markRewritten(user, PersonContentSurface.PROFILE, update);
		}
		if (change.locale() != null) {
			user.setLocale(change.locale());
			update.set("locale", user.getLocale());
		}
		if (change.timezone() != null) {
			user.setTimezone(zone);
			update.set("timezone", zone);
		}
		if (change.timePreferences() != null) {
			user.setTimePreferences(change.timePreferences());
			update.set("timePreferences", user.getTimePreferences());
		}
		if (change.tint() != null) {
			TintPreferences tint = change.tint().sanitized();
			user.setTint(tint);
			update.set("tint", tint);
		}
		if (update.getUpdateObject().isEmpty()) {
			return user;
		}
		mongo.updateFirst(Query.query(Criteria.where("_id").is(user.getId())), update, User.class);
		textFound(user, texts);
		return user;
	}

	/** Hands what the text check found in [user]'s profile to moderation, one field at a time. */
	private void textFound(User user, TextCheck.Verdicts texts) {
		textCheck.afterSave(new ContentRef(ContentKind.PERSON, user.getId(), null, null), texts);
	}

	/**
	 * Baseline default password length (used by the demo seeder and mirrored by the
	 * {@code hinata.security.password-min-length} env default). NOT the enforcement
	 * value — {@link #validatePassword} reads the effective minimum from
	 * {@link com.ahmadre.hinata.auth.SecurityPolicy}, which an admin can raise.
	 */
	public static final int MIN_PASSWORD_LENGTH = 10;

	/** The longest password accepted, in UTF-8 bytes; an umlaut takes two, an emoji four. Kept at BCrypt's limit so older BCrypt hashes still match. */
	static final int PASSWORD_MAX_BYTES = 72;

	private final UserRepository users;
	private final PasswordEncoder passwordEncoder;
	private final MongoTemplate mongo;
	private final ApplicationEventPublisher events;
	private final com.ahmadre.hinata.audit.AuditService audit;
	private final com.ahmadre.hinata.notification.NotificationService notifications;
	private final com.ahmadre.hinata.auth.SecurityPolicy securityPolicy;
	private final com.ahmadre.hinata.common.UserWords words;

	/** Names, positions and pronouns are checked before they are stored (HIN-176). */
	private final TextCheck textCheck;
	private final com.ahmadre.hinata.me.ConfirmationAttempts confirmationAttempts;

	public User get(String id) {
		return users.findById(id).orElseThrow(() -> ApiException.notFound("user"));
	}

	/**
	 * Resolves an e-mail address to the account that owns it, for attributing content
	 * that arrives from outside an authenticated session (e-mail ingestion). Empty when
	 * the address belongs to nobody or to an account that cannot act on the platform
	 * (deactivated, still-pending invite, awaiting approval) — such an account would
	 * never see the attribution or receive the notifications, so attributing to it
	 * would only mislead.
	 *
	 * <p>An inbound {@code From} header is unauthenticated and trivially spoofable, so
	 * callers must treat the result as attribution only and never derive permission
	 * from it.
	 */
	public Optional<User> findActiveByEmail(String email) {
		if (email == null || email.isBlank()) {
			return Optional.empty();
		}
		return users.findByEmailIgnoreCase(email.trim()).filter(User::isActive);
	}

	/**
	 * Refuses to take [user] out of action while they are the last active holder of a role
	 * an instance cannot be without: organisation admins decide timesheets and absences,
	 * moderators decide reports, and with nobody left those decisions would reach nobody.
	 * For deactivating and deleting; administrators have their own check, with a message for
	 * each way out.
	 */
	public void requireAnotherActiveHolderOfEachRole(User user) {
		if (user.isOrgAdmin()) {
			requireAnotherActiveHolder(Role.ORG_ADMIN, user, "error.user.cannotRemoveLastOrgAdmin");
		}
		if (user.isModerator()) {
			requireAnotherActiveHolder(Role.MODERATOR, user, "error.user.cannotRemoveLastModerator");
		}
	}

	private void requireAnotherActiveHolder(Role role, User user, String messageKey) {
		if (users.countByRolesContainingAndActiveIsTrueAndIdNot(role, user.getId()) == 0) {
			throw ApiException.conflict(messageKey);
		}
	}

	/**
	 * Permanently removes a user and scrubs the references that would otherwise
	 * dangle: their in-app notifications are dropped, issues assigned to them are
	 * unassigned, they are removed from every watcher list and the change mails
	 * still queued for them are discarded. Historical author references (reporter,
	 * comment authors, {@code work_items.userId}) are intentionally retained: the
	 * logged hours stay in the project's record under an id that no longer
	 * resolves to a person — the same pseudonym convention as comment authors.
	 */
	public void delete(User user) {
		String id = user.getId();
		mongo.remove(new Query(Criteria.where("userId").is(id)), "notifications");
		// Remove the user from every assignee list and re-derive the primary
		// assignee for those issues (setAssigneeIds keeps assigneeId in sync).
		for (com.ahmadre.hinata.issue.Issue issue :
				mongo.find(new Query(Criteria.where("assigneeIds").is(id)),
						com.ahmadre.hinata.issue.Issue.class)) {
			java.util.List<String> remaining = new java.util.ArrayList<>(issue.getAssigneeIds());
			remaining.remove(id);
			issue.setAssigneeIds(remaining);
			mongo.save(issue);
		}
		// Clear the legacy single field for any un-migrated doc not covered above.
		mongo.updateMulti(new Query(Criteria.where("assigneeId").is(id)),
				new Update().unset("assigneeId"), "issues");
		mongo.updateMulti(new Query(Criteria.where("watcherIds").is(id)),
				new Update().pull("watcherIds", id), "issues");
		mongo.updateMulti(new Query(Criteria.where("participantIds").is(id)),
				new Update().pull("participantIds", id).pull("participantMeta", new org.bson.Document("userId", id)),
				"issues");
		// The subscriptions are gone; the mails queued for them would otherwise
		// outlive the account by up to half an hour — and the rows themselves hold
		// the deleted user's id alongside field values that can name other users.
		mongo.remove(new Query(Criteria.where("userId").is(id)), "issue_mail_digests");
		users.delete(user);
		// Announced rather than enumerated. Optional modules hold personal state
		// of their own — a running timer, and later calendar subscriptions and
		// working hours — and a list of collections here would be a list this
		// class has to keep correct about features it must not know exist. The
		// module clears its own and is responsible for not letting a failure of
		// its cleanup undo an erasure that has already happened.
		events.publishEvent(new UserDeletedEvent(id));
		log.info("Deleted user {} ({}) and scrubbed dangling references", id, user.getUsername());
	}

	/**
	 * A user account has been permanently removed.
	 *
	 * <p>Published after the account is gone, so a listener that fails cannot
	 * leave an erasure half-done: what remains is a stray document somebody has
	 * to sweep, not a live account the user asked to have deleted.
	 *
	 * <p>Listeners hold personal state keyed by {@code userId} and are expected to
	 * delete it. Anything that is part of the project's record — logged hours,
	 * authorship — stays under an id that no longer resolves, which is the
	 * pseudonymisation convention {@link #delete} documents.
	 */
	public record UserDeletedEvent(String userId) {
	}

	/**
	 * An account came in by itself and can be used now: the first sign-in with Apple, Google or
	 * SSO created it without waiting for an administrator, or completed an invitation.
	 */
	public record UserJoinedEvent(String userId) {
	}

	/** Announces that [user] joined, see {@link UserJoinedEvent}. */
	public void announceJoined(User user) {
		events.publishEvent(new UserJoinedEvent(user.getId()));
	}

	public User createLocal(String email, String username, String displayName, String rawPassword,
			Set<Role> roles) {
		validatePassword(rawPassword);
		textCheck.require(new TextCheck.Entry(TextField.USERNAME, username, null),
				new TextCheck.Entry(TextField.DISPLAY_NAME, displayName, null));
		if (users.existsByEmailIgnoreCase(email)) {
			throw ApiException.conflict("error.user.emailInUse");
		}
		if (users.existsByUsernameIgnoreCase(username)) {
			throw ApiException.conflict("error.user.usernameInUse");
		}
		return users.save(User.builder()
				.email(email.toLowerCase(Locale.ROOT))
				.username(username)
				.displayName(displayName)
				.passwordHash(passwordEncoder.encode(rawPassword))
				.roles(roles)
				.origin(User.Origin.LOCAL)
				.build());
	}

	/**
	 * Creates a self-registered LOCAL account from the public sign-up flow. The
	 * account is inactive and unverified until the user proves their email via the
	 * verification link; {@code active}/{@code emailVerified} are flipped by
	 * {@code RegistrationService} once verified (and, when required, approved).
	 */
	public User createSelfRegistered(String email, String username, String displayName,
			String rawPassword) {
		validatePassword(rawPassword);
		TextCheck.Verdicts texts = textCheck.require(new TextCheck.Entry(TextField.USERNAME, username, null),
				new TextCheck.Entry(TextField.DISPLAY_NAME, displayName, null));
		if (users.existsByEmailIgnoreCase(email)) {
			throw ApiException.conflict("error.user.emailInUse");
		}
		if (users.existsByUsernameIgnoreCase(username)) {
			throw ApiException.conflict("error.user.usernameInUse");
		}
		User created = users.save(User.builder()
				.email(email.toLowerCase(Locale.ROOT))
				.username(username)
				.displayName(displayName != null && !displayName.isBlank() ? displayName : username)
				.passwordHash(passwordEncoder.encode(rawPassword))
				.roles(new java.util.HashSet<>(Set.of(Role.MEMBER)))
				.origin(User.Origin.LOCAL)
				.active(false)
				.emailVerified(false)
				.awaitingApproval(false)
				.build());
		textFound(created, texts);
		return created;
	}

	/**
	 * Creates a still-pending, password-less LOCAL invite. The caller supplies the
	 * already-hashed one-time token and its expiry; the account stays inactive until
	 * the invitee accepts (see the public invite-accept flow).
	 */
	public User createInvited(String email, String displayName, Set<Role> roles, String invitedBy,
			String inviteTokenHash, Instant invitedAt, Instant inviteExpiresAt) {
		String normalized = email.toLowerCase(Locale.ROOT);
		// The name the administrator wrote is checked; one made from the address is replaced.
		textCheck.require(displayName, TextField.DISPLAY_NAME, null);
		String username = uniqueUsernameFrom(normalized);
		if (textCheck.verdict(username, TextField.USERNAME, null).blocked()) {
			username = neutralUsername();
		}
		return users.save(User.builder()
				.email(normalized)
				.username(username)
				.displayName(displayName)
				.roles(roles)
				.origin(User.Origin.LOCAL)
				.active(false)
				.emailVerified(false)
				.invitedAt(invitedAt)
				.invitedBy(invitedBy)
				.inviteTokenHash(inviteTokenHash)
				.inviteExpiresAt(inviteExpiresAt)
				.build());
	}

	private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

	/**
	 * A username that says nothing ({@code user-<6 hex>}), for one the text check refuses where a
	 * refusal would lock somebody out: a name made from an address or sent by a provider (HIN-176).
	 */
	public String neutralUsername() {
		for (int attempt = 0; attempt < 5; attempt++) {
			byte[] random = new byte[3];
			RANDOM.nextBytes(random);
			String candidate = "user-" + java.util.HexFormat.of().formatHex(random);
			if (!users.existsByUsernameIgnoreCase(candidate)) {
				return candidate;
			}
		}
		return "user-" + java.util.UUID.randomUUID().toString().substring(0, 8);
	}

	public void changePassword(User user, String currentPassword, String newPassword) {
		// Each try counts towards the account's lock: the session alone must not be able to guess
		// the password here and then confirm anything else with it.
		if (!confirmationAttempts.check(com.ahmadre.hinata.me.ConfirmationAttempts.Scope.ACCOUNT, user.getId(),
				() -> user.getPasswordHash() != null
						&& passwordEncoder.matches(currentPassword, user.getPasswordHash()))) {
			throw ApiException.badRequest("error.user.currentPasswordIncorrect");
		}
		validatePassword(newPassword);
		user.setPasswordHash(passwordEncoder.encode(newPassword));
		// Ends a sign-in that is still waiting for its code, as a reset does.
		user.setPasswordChangedAt(java.time.Instant.now());
		users.save(user);
		audit.event(com.ahmadre.hinata.audit.AuditAction.PASSWORD_CHANGED).actor(user).log();
		notifications.notifySecurityAlert(user,
				words.of(user, "notify.security.passwordChanged.title"),
				words.of(user, "notify.security.passwordChanged.body"));
	}

	/**
	 * Validates a raw password against the <em>effective</em> minimum length, which
	 * an admin can raise at runtime via the Security panel ({@link
	 * com.ahmadre.hinata.auth.SecurityPolicy} resolves DB-over-env). Never uses a
	 * hardcoded constant, so this is the single enforcement point for the policy.
	 */
	public void validatePassword(String rawPassword) {
		int min = securityPolicy.passwordMinLength();
		if (rawPassword == null || rawPassword.length() < min) {
			throw ApiException.badRequest("error.user.passwordTooShort", min);
		}
		// Older BCrypt hashes read only this many bytes, so the limit stays.
		if (rawPassword.getBytes(StandardCharsets.UTF_8).length > PASSWORD_MAX_BYTES) {
			throw ApiException.badRequest("error.user.passwordTooLong");
		}
	}

	/**
	 * A free username made from the part of [email] before the {@code @}, or from all of it where
	 * it has none. Characters a username cannot hold are dropped, and a part with none left, as in
	 * {@code ü@example.org}, becomes {@code user}.
	 */
	String uniqueUsernameFrom(String email) {
		int at = email.indexOf('@');
		String base = (at > 0 ? email.substring(0, at) : email).replaceAll("[^a-zA-Z0-9._-]", "");
		if (base.isEmpty()) {
			base = "user";
		}
		String candidate = base;
		int suffix = 1;
		while (users.existsByUsernameIgnoreCase(candidate)) {
			candidate = base + suffix++;
		}
		return candidate;
	}
}
