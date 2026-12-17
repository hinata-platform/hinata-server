package com.ahmadre.hinata.user;

import com.ahmadre.openfle.mongodb.EncryptedField;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Builder;
import lombok.Data;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.index.TextIndexed;
import org.springframework.data.mongodb.core.mapping.Document;

import com.ahmadre.hinata.content.ContentMark;
import com.ahmadre.hinata.me.NotificationPreferences;
import com.ahmadre.hinata.me.TimePreferences;
import com.ahmadre.hinata.me.TintPreferences;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Data
@Builder
@Document("users")
// The user directory (active users, sorted by displayName) is fetched on every
// issue open; this compound serves the common empty-query path as a pre-sorted
// IXSCAN instead of a COLLSCAN + in-memory sort.
@CompoundIndex(name = "active_displayName", def = "{'active': 1, 'displayName': 1}")
// The people with a time target of their own, walked by _id in batches by the
// reminder job (HIN-92) four times an hour. Partial, so it holds those few
// accounts and nobody else; the flag is the equality, _id the cursor.
@CompoundIndex(name = "time_targets_id", def = "{'timePreferences.targetsSet': 1, '_id': 1}",
		partialFilter = "{'timePreferences.targetsSet': true}")
// The suspension job's due accounts and the moderation's list of suspended ones (HIN-172).
@CompoundIndex(name = "suspension_until", def = "{'suspension.until': 1}",
		partialFilter = "{'suspension.until': {$type: 'date'}}")
@CompoundIndex(name = "suspended", def = "{'suspension.at': -1, '_id': -1}",
		partialFilter = "{'suspension.at': {$exists: true}}")
// The active moderators and admins, read for every notice moderation sends (HIN-170).
@CompoundIndex(name = "roles_active", def = "{'roles': 1, 'active': 1}")
// An SSO sign-in finds its account by the provider's key for the person (HIN-179). Unique, so
// one identity can never hold two accounts; partial, so the accounts without one cost nothing.
@CompoundIndex(name = "sso_link",
		def = "{'ssoLink.provider': 1, 'ssoLink.issuer': 1, 'ssoLink.subject': 1}",
		unique = true, partialFilter = "{'ssoLink.subject': {$exists: true}}")
// A sign-in with Apple or Google finds its account by the subject Connect derives for this server
// (HP-24). Unique across accounts, so one subject never holds two; partial, as above.
@CompoundIndex(name = "social_link", def = "{'socialLinks.provider': 1, 'socialLinks.subject': 1}",
		unique = true, partialFilter = "{'socialLinks.subject': {$exists: true}}")
public class User {

	public enum Origin { LOCAL, OIDC, SAML, LDAP }

	@Id
	private String id;

	@Indexed(unique = true)
	private String email;

	@Indexed(unique = true)
	@TextIndexed(weight = 5)
	private String username;

	@TextIndexed(weight = 10)
	private String displayName;

	/** Password hash (Argon2id, older ones BCrypt); null for SSO-provisioned accounts. Never serialized. */
	@JsonIgnore
	private String passwordHash;

	@Builder.Default
	private Set<Role> roles = new HashSet<>(Set.of(Role.MEMBER));

	@Builder.Default
	private Origin origin = Origin.LOCAL;

	/**
	 * The identity at an SSO provider this account is bound to, or null. An SSO sign-in finds
	 * its account through this, not through the address; see {@link SsoAccounts}. Never
	 * serialized with the user: the subject is the provider's key for the person, which only the
	 * person's own data export names, and administrators see only whether there is one.
	 */
	@JsonIgnore
	private SsoLink ssoLink;

	/**
	 * The Apple and Google identities this account is bound to (HP-24), at most one per provider;
	 * absent on every account without one. Apart from {@link #ssoLink}: an account can have both,
	 * and an administrator's SSO unbinding must not touch these. Never serialized, as above.
	 */
	@JsonIgnore
	private List<SsoLink> socialLinks;

	/** Never null: an account stored before HP-24, or never bound, has none. */
	public List<SsoLink> getSocialLinks() {
		return socialLinks == null ? List.of() : socialLinks;
	}

	/** The providers this account is bound to ({@code apple}, {@code google}), in the order linked. */
	@JsonIgnore
	public List<String> socialProviders() {
		return getSocialLinks().stream().map(SsoLink::provider).distinct().toList();
	}

	/**
	 * The provider whose first sign-in made this account, or null for one made any other way. A
	 * sign-in with Apple or Google that creates an account binds it in the same write, so its link
	 * dates from the account's creation; an invited account, or one linked later, has none.
	 */
	@JsonIgnore
	public String createdWith() {
		if (origin != Origin.LOCAL || invitedAt != null || createdAt == null) {
			return null;
		}
		return getSocialLinks().stream()
				.filter(link -> link.linkedAt() != null
						&& java.time.Duration.between(createdAt, link.linkedAt()).abs()
								.compareTo(CREATED_WITH_WINDOW) <= 0)
				.map(SsoLink::provider)
				.findFirst().orElse(null);
	}

	/** How far a link may lie from the account's creation and still be the one that made it. */
	private static final java.time.Duration CREATED_WITH_WINDOW = java.time.Duration.ofMinutes(1);

	/** Whether this account is bound to an identity at [provider] ({@code apple}, {@code google}). */
	public boolean hasSocialLink(String provider) {
		return getSocialLinks().stream().anyMatch(link -> link.provider().equals(provider));
	}

	/**
	 * Whether the account has a password to sign in with. One made by Apple or Google has none until
	 * its owner sets one through "forgot password"; an SSO account never has one.
	 */
	public boolean hasPassword() {
		return passwordHash != null && !passwordHash.isBlank();
	}

	/**
	 * Where this user's picture is served from, or null. The URL carries the
	 * picture's {@code bh} BlurHash as a query parameter — see
	 * {@code AvatarService}, which is also what generates it: every response
	 * that mentions an avatar already carries this string, so the placeholder
	 * needs no new field in a dozen DTOs to reach the client.
	 */
	private String avatarUrl;

	/** Job title shown e.g. in the dashboard performance ranking. */
	@TextIndexed(weight = 3)
	private String title;

	/** Free-text pronouns (e.g. "she/her"), set by the user themselves. */
	private String pronouns;

	@Builder.Default
	private String locale = "en";

	/**
	 * IANA zone the user works in (e.g. {@code Europe/Berlin}), set by the app
	 * from the device; null means the instance default. Resolved through
	 * {@link UserZones}, never read directly.
	 */
	private String timezone;

	@Builder.Default
	private boolean active = true;

	/**
	 * Set while moderation keeps the account out (HIN-172), always together with
	 * {@code active = false}: an account is never active and suspended at once.
	 */
	private Suspension suspension;

	/**
	 * What moderation removed from the profile, by field (HIN-169): {@code avatar} and the
	 * profile's words. Absent on every account it never touched.
	 */
	private Map<String, ContentMark> moderation;

	/**
	 * The newest version of the house rules this person accepted (HIN-175); null before the first.
	 * Boxed, because every account stored before the rules has none.
	 */
	private Integer rulesAcceptedVersion;

	@CreatedDate
	private Instant createdAt;

	@LastModifiedDate
	private Instant updatedAt;

	// --- Self-service account state (/me surface) ----------------------------

	/** Whether {@link #email} has been proven (double-opt-in). */
	@Builder.Default
	private boolean emailVerified = true;

	/** Set while a change to {@link #email} awaits confirmation at the new address. */
	private String pendingEmail;

	/** Hash (Argon2id, older ones BCrypt) of the pending email-change token; never serialized. */
	@JsonIgnore
	private String emailChangeTokenHash;

	private Instant emailChangeExpiresAt;

	/** Hash (Argon2id, older ones BCrypt) of the one-time password-reset token; never serialized. */
	@JsonIgnore
	private String passwordResetTokenHash;

	private Instant passwordResetExpiresAt;

	private Instant passwordChangedAt;

	// --- Self-registration + email verification ------------------------------

	/** Hash (Argon2id, older ones BCrypt) of the one-time email-verification token; never serialized. */
	@JsonIgnore
	private String emailVerificationTokenHash;

	private Instant emailVerificationExpiresAt;

	/**
	 * Set for a self-registered user who has verified their email but still needs
	 * an admin to approve them (only when the admin-approval flag is enabled).
	 * The account stays {@link #active} == false until approved.
	 */
	@Builder.Default
	private boolean awaitingApproval = false;

	// --- Admin invite lifecycle ----------------------------------------------

	/** When an admin invited this (still-pending) local account; null once joined. */
	private Instant invitedAt;

	/** userId of the admin who issued the latest invitation. */
	private String invitedBy;

	/** First accepted invite / first successful sign-in. Backfilled to {@link #createdAt}. */
	private Instant joinedAt;

	/** Hash (Argon2id, older ones BCrypt) of the one-time invite token; never serialized. */
	@JsonIgnore
	private String inviteTokenHash;

	private Instant inviteExpiresAt;

	// --- Two-factor (TOTP) ---------------------------------------------------

	@Builder.Default
	private boolean totpEnabled = false;

	/** Active Base32 TOTP secret; never serialized. Encrypt at rest in prod. */
	@JsonIgnore
	@EncryptedField("user.totpSecret")
	private String totpSecret;

	/** Base32 secret held during enrolment until the first code verifies. */
	@JsonIgnore
	@EncryptedField("user.totpPendingSecret")
	private String totpPendingSecret;

	/** Hashes (Argon2id, older ones BCrypt) of the unused recovery codes; never serialized. */
	@JsonIgnore
	@Builder.Default
	private List<String> recoveryCodeHashes = new ArrayList<>();

	/**
	 * The sender domains whose external images this person loads without being asked (HIN-181),
	 * at most {@code TrustedImageSenderService.MAX_DOMAINS}. Their own and nobody else's: never
	 * serialized with the user, only listed to themselves. Absent in documents written before.
	 */
	@JsonIgnore
	private List<TrustedImageSender> trustedImageSenders;

	/** Never null: a person stored before HIN-181 trusts nobody. */
	public List<TrustedImageSender> getTrustedImageSenders() {
		return trustedImageSenders == null ? List.of() : trustedImageSenders;
	}

	/**
	 * How this person last chose to look at each page (HP-39): a board's grouping, the issue
	 * list's sort, the calendar's span. Keys and values are short words the app defines; see
	 * {@code ViewPreferenceService}, which writes and bounds both (and, once, the migration
	 * {@code ViewPreferenceBoardTopics}). Read back through
	 * {@code GET /api/v1/me}, never serialized with the user. Absent in documents written before.
	 */
	@JsonIgnore
	private Map<String, String> viewPreferences;

	/** Never null: a person stored before HP-39 chose nothing yet. */
	public Map<String, String> getViewPreferences() {
		return viewPreferences == null ? Map.of() : viewPreferences;
	}

	private Instant totpEnabledAt;

	// --- Notification preferences (matrix + master channel switches) ---------

	@Builder.Default
	private NotificationPreferences notificationPreferences = NotificationPreferences.defaults();

	// --- Time-tracking preferences (pomodoro lengths, countdown, sound) ------

	/**
	 * How this person's timer counts. Null on every account created before the
	 * field existed, which is why nothing reads it directly — see
	 * {@link TimePreferences#sanitized()} and {@code MeService}.
	 */
	@Builder.Default
	private TimePreferences timePreferences = TimePreferences.defaults();

	// --- Tint (HIN-150) -------------------------------------------------------

	/**
	 * The colour this person gives the app. Null on accounts created before the
	 * field existed; {@code MeResponse.from} resolves that to the defaults, as it
	 * does for {@link #timePreferences}.
	 */
	@Builder.Default
	private TintPreferences tint = TintPreferences.defaults();

	/**
	 * When this person first confirmed they had read the time-tracking privacy
	 * notice. Evidence that they were informed (Art. 13 DSGVO), never consent —
	 * working time is not processed on consent. Null until then; the first moment
	 * is kept.
	 */
	private Instant timePrivacyAcknowledgedAt;

	/**
	 * When an administrator last changed this person's sign-in address, or null.
	 * For a day after that, no administrator may send a password reset: the two
	 * together would be a way into somebody else's account (HIN-129).
	 */
	private Instant emailChangedByAdminAt;

	/**
	 * When the person last confirmed a new sign-in address themselves, or null. An account without
	 * a password gets no reset link for a week after that: a stolen session could otherwise move
	 * the address and turn the session into a password (HP-24).
	 */
	private Instant emailChangedAt;

	/** Whether the person changed the sign-in address themselves within the week before [now]. */
	public boolean emailChangedWithinAWeek(Instant now) {
		return emailChangedAt != null && emailChangedAt.isAfter(now.minus(java.time.Duration.ofDays(7)));
	}

	/** Whether an administrator changed the sign-in address within the day before [now]. */
	public boolean emailChangedByAdminWithinADay(Instant now) {
		return emailChangedByAdminAt != null && emailChangedByAdminAt.isAfter(now.minus(java.time.Duration.ofDays(1)));
	}

	public boolean isAdmin() {
		return roles != null && roles.contains(Role.ADMIN);
	}

	/** Whether this person runs the organisation's time, absence and billing side. See {@link Role}. */
	public boolean isOrgAdmin() {
		return roles != null && roles.contains(Role.ORG_ADMIN);
	}

	/** Whether moderation keeps the account out right now (HIN-172). */
	public boolean isSuspended() {
		return suspension != null;
	}

	/** Whether this person reviews reported content and decides on it. See {@link Role}. */
	public boolean isModerator() {
		return roles != null && roles.contains(Role.MODERATOR);
	}

	public boolean isSso() {
		return origin != null && origin != Origin.LOCAL;
	}

	/**
	 * Whether a directory decides about this account: it came from OIDC, SAML or LDAP, or a local
	 * account was bound to such an identity by its address. Neither may link Apple or Google, or
	 * the account would stay reachable after the directory locked the person out.
	 */
	public boolean isDirectoryBound() {
		return isSso() || ssoLink != null;
	}

	/** A still-pending invitation: created by an admin but never accepted. */
	public boolean isInvitePending() {
		return invitedAt != null && joinedAt == null;
	}

	/** A verified self-registration awaiting an admin's approval. */
	public boolean isPendingApproval() {
		return awaitingApproval;
	}

	public int recoveryCodesRemaining() {
		return recoveryCodeHashes == null ? 0 : recoveryCodeHashes.size();
	}
}
