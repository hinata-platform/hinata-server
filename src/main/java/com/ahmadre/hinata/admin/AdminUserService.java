package com.ahmadre.hinata.admin;

import com.ahmadre.hinata.auth.CurrentUser;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.richtext.TextCheck;
import com.ahmadre.hinata.richtext.TextField;
import com.ahmadre.hinata.me.AccountMailService;
import com.ahmadre.hinata.me.SessionService;
import com.ahmadre.hinata.notification.GatewayService;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.SsoAccounts;
import com.ahmadre.hinata.user.SsoLink;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.user.UserService;
import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Business logic for the admin user-management board: a paginated directory and
 * the full account lifecycle (invite · resend · activate/deactivate · promote/
 * revoke admin · password reset · revoke sessions · edit · delete). Every
 * destructive path is guarded by the last-active-admin and self-action
 * invariants the UI also enforces, so the server is authoritative.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminUserService {

	private static final SecureRandom RANDOM = new SecureRandom();
	private static final long INVITE_TTL_DAYS = 7;
	private static final long RESET_TTL_MINUTES = 30;

	private final UserRepository users;
	private final UserService userService;
	private final SsoAccounts ssoAccounts;
	private final SessionService sessions;
	private final NotificationService notifications;
	private final GatewayService gateway;
	private final AdminMailService adminMail;
	private final com.ahmadre.hinata.notification.MailService mail;
	private final AccountMailService accountMail;
	private final CurrentUser currentUser;
	private final PasswordEncoder passwordEncoder;
	private final AuditService audit;
	private final SuspensionService suspensions;

	/** A name or a position an administrator writes is checked like one the person writes (HIN-176). */
	private final TextCheck textCheck;

	// --- Read: filter + sort + paginate --------------------------------------

	public AdminUserListResponse list(String query, String role, String status,
			String origin, String sortKey, String dir, int page, int perPage) {
		String term = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		List<User> all = users.findAll();
		// Everybody's sessions in one read: the default sort is by last activity, and asking per
		// person inside the comparator cost two reads per comparison.
		Map<String, SessionService.Activity> activity = sessions.activityByUser();

		List<User> filtered = all.stream().filter(u -> {
			if (role != null && !role.isBlank() && !hasListedRole(u, role)) return false;
			if (status != null && !status.isBlank() && !status.equalsIgnoreCase(status(u))) return false;
			if (origin != null && !origin.isBlank() && !origin.equalsIgnoreCase(source(u))) return false;
			if (!term.isEmpty()) {
				return contains(u.getDisplayName(), term) || contains(u.getEmail(), term)
						|| contains(u.getTitle(), term) || contains(u.getUsername(), term);
			}
			return true;
		}).sorted(comparator(sortKey, dir, activity)).toList();

		long total = filtered.size();
		int pp = Math.max(1, perPage);
		int pages = Math.max(1, (int) Math.ceil((double) total / pp));
		int current = Math.min(Math.max(1, page), pages);
		int from = (current - 1) * pp;
		int to = (int) Math.min(from + (long) pp, total);
		List<AdminUserResponse> items = (from >= total ? List.<User>of() : filtered.subList(from, to))
				.stream().map(u -> toResponse(u, activityOf(activity, u))).toList();
		return new AdminUserListResponse(items, total, current, pp, counts(all));
	}

	/** Global KPI tallies across every user (independent of the active filters). */
	private AdminUserListResponse.Counts counts(List<User> all) {
		long total = all.size();
		long admins = all.stream().filter(User::isAdmin).count();
		long active = all.stream().filter(u -> u.isActive() && !u.isInvitePending()).count();
		long invited = all.stream().filter(User::isInvitePending).count();
		long expired = all.stream().filter(this::inviteExpired).count();
		long pending = all.stream().filter(User::isPendingApproval).count();
		long disabled = all.stream()
				.filter(u -> !u.isActive() && !u.isInvitePending() && !u.isPendingApproval()).count();
		long activeAdmins = all.stream()
				.filter(u -> u.isAdmin() && u.isActive() && !u.isInvitePending()).count();
		return new AdminUserListResponse.Counts(total, admins, active, invited, expired,
				disabled, activeAdmins, pending);
	}

	private boolean inviteExpired(User u) {
		return u.isInvitePending() && u.getInviteExpiresAt() != null
				&& u.getInviteExpiresAt().isBefore(Instant.now());
	}

	private Comparator<User> comparator(String key, String dir, Map<String, SessionService.Activity> activity) {
		Comparator<User> cmp = switch (key == null ? "lastActive" : key) {
			case "name" -> Comparator.comparing(u -> safe(u.getDisplayName()));
			case "role" -> Comparator.comparing(this::effectiveRole);
			case "origin" -> Comparator.comparing(AdminUserService::source);
			case "status" -> Comparator.comparing(this::status);
			case "joinedAt" -> Comparator.comparing(u -> orEpoch(u.getJoinedAt()));
			default -> Comparator.comparing(u -> orEpoch(activityOf(activity, u).lastActive()));
		};
		return "asc".equalsIgnoreCase(dir) ? cmp : cmp.reversed();
	}

	// --- Lifecycle: create ---------------------------------------------------

	/** Creates a local account directly (admin "add user"), then audits it. */
	public User createLocal(String email, String username, String displayName, String password,
			Set<Role> roles) {
		User created = userService.createLocal(email, username, displayName, password, roles);
		audit.event(AuditAction.USER_CREATED).actor(actingAdmin()).target(created)
				.meta("role", created.isAdmin() ? "ADMIN" : "MEMBER").log();
		return created;
	}

	// --- Lifecycle: invite ---------------------------------------------------

	/** Outcome of a bulk invite/resend so the admin sees what actually happened. */
	public record InviteResult(int sent, int failed, int skipped) {
	}

	/**
	 * Invites each email. A still-pending invite is re-issued (fresh token) and
	 * re-sent; an address that already belongs to an active member is skipped;
	 * a new address creates a pending account. Emails are sent SYNCHRONOUSLY and
	 * sequentially (so a bulk burst doesn't open many parallel SMTP connections),
	 * and only deliveries the SMTP server accepted are counted as {@code sent}.
	 */
	public InviteResult invite(List<String> emails, boolean admin, String message) {
		Set<Role> roles = admin ? Set.of(Role.ADMIN, Role.MEMBER) : Set.of(Role.MEMBER);
		String inviterId = currentUser.requireId();
		String inviterName = users.findById(inviterId).map(User::getDisplayName).orElse(mail.organizationName());
		int sent = 0, failed = 0, skipped = 0;
		for (String raw : emails) {
			String email = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
			if (email.isEmpty()) continue;
			String secret = randomToken();
			Instant now = Instant.now();
			User existing = users.findByEmailIgnoreCase(email).orElse(null);
			User invited;
			if (existing != null) {
				if (!existing.isInvitePending()) {
					skipped++; // already an active member — nothing to invite
					continue;
				}
				// Re-issue a fresh token for the still-pending invite and resend.
				existing.setInviteTokenHash(passwordEncoder.encode(secret));
				existing.setInviteExpiresAt(now.plus(INVITE_TTL_DAYS, ChronoUnit.DAYS));
				existing.setInvitedAt(now);
				existing.setInvitedBy(inviterId);
				invited = users.save(existing);
			}
			else {
				invited = userService.createInvited(email, deriveName(email), roles, inviterId,
						passwordEncoder.encode(secret), now, now.plus(INVITE_TTL_DAYS, ChronoUnit.DAYS));
			}
			if (adminMail.sendInvite(invited, inviteUrl(invited.getId(), secret), message, inviterName)) {
				audit.event(AuditAction.USER_INVITED).actor(inviterId, inviterName)
						.target(invited).meta("role", admin ? "ADMIN" : "MEMBER").log();
				sent++;
			}
			else {
				// The pending account remains so the admin can retry via resend.
				failed++;
			}
		}
		log.info("Invite batch by {}: sent={} failed={} skipped={}", inviterName, sent, failed, skipped);
		return new InviteResult(sent, failed, skipped);
	}

	public InviteResult resend(List<String> ids) {
		String inviterId = currentUser.requireId();
		String inviterName = users.findById(inviterId).map(User::getDisplayName).orElse(mail.organizationName());
		int sent = 0, failed = 0, skipped = 0;
		for (String id : ids) {
			User u = userService.get(id);
			if (!u.isInvitePending()) {
				skipped++;
				continue;
			}
			String secret = randomToken();
			u.setInviteTokenHash(passwordEncoder.encode(secret));
			u.setInviteExpiresAt(Instant.now().plus(INVITE_TTL_DAYS, ChronoUnit.DAYS));
			u.setInvitedAt(Instant.now());
			u.setInvitedBy(inviterId);
			users.save(u);
			if (adminMail.sendInvite(u, inviteUrl(u.getId(), secret), null, inviterName)) sent++;
			else failed++;
		}
		log.info("Resend batch by {}: sent={} failed={} skipped={}", inviterName, sent, failed, skipped);
		return new InviteResult(sent, failed, skipped);
	}

	// --- Lifecycle: status / role --------------------------------------------

	public void setStatus(List<String> ids, String status) {
		boolean activate = "ACTIVE".equalsIgnoreCase(status);
		for (String id : ids) {
			User u = userService.get(id);
			if (u.isInvitePending()) continue; // invites have no active/disabled state
			if (u.isSuspended()) {
				// One way out of a suspension, whatever the door (HIN-172): activating lifts it,
				// deactivating ends it and keeps the account out without an end.
				if (activate) {
					suspensions.lift(u, SuspensionService.LiftReason.ADMIN, actingAdmin(), null);
				}
				else if (suspensions.lift(u, SuspensionService.LiftReason.DEACTIVATED, actingAdmin(), null)) {
					notifications.notifyAccountDeactivated(u);
					audit.event(AuditAction.USER_DEACTIVATED).actor(actingAdmin()).target(u).log();
				}
				continue;
			}
			boolean wasActive = u.isActive();
			if (!activate) {
				if (u.getId().equals(currentUser.requireId())) {
					throw ApiException.badRequest("error.user.cannotDeactivateSelf");
				}
				if (u.isAdmin()) requireAnotherActiveAdmin(u, "error.user.cannotDeactivateLastAdmin");
				userService.requireAnotherActiveHolderOfEachRole(u);
				sessions.revokeAll(u.getId()); // deactivation forces sign-out everywhere
			}
			u.setActive(activate);
			User saved = users.save(u);
			if (saved.isActive() != wasActive) {
				if (saved.isActive()) notifications.notifyAccountActivated(saved);
				else notifications.notifyAccountDeactivated(saved);
				audit.event(saved.isActive() ? AuditAction.USER_ACTIVATED : AuditAction.USER_DEACTIVATED)
						.actor(actingAdmin()).target(saved).log();
			}
		}
	}

	/**
	 * Lifts the suspension of account [id] (HIN-172) with an administrator's [note]. Who decided it
	 * and why stays with moderation; the moderators hear that an administrator lifted it.
	 */
	public void liftSuspension(String id, String note) {
		User u = userService.get(id);
		if (!suspensions.lift(u, SuspensionService.LiftReason.ADMIN, actingAdmin(), note)) {
			throw ApiException.conflict("error.user.notSuspended");
		}
	}

	/**
	 * Approves verified self-registrations that are waiting for admin sign-off
	 * (the {@code requireAdminApproval} flow): activates the account, clears the
	 * pending flag and notifies the user their account is live.
	 */
	public void approve(List<String> ids) {
		for (String id : ids) {
			User u = userService.get(id);
			if (!u.isPendingApproval()) continue;
			u.setAwaitingApproval(false);
			u.setActive(true);
			if (u.getJoinedAt() == null) u.setJoinedAt(Instant.now());
			User saved = users.save(u);
			notifications.notifyAccountActivated(saved);
			audit.event(AuditAction.USER_APPROVED).actor(actingAdmin()).target(saved).log();
		}
	}

	public void setRole(List<String> ids, String role) {
		boolean admin = "ADMIN".equalsIgnoreCase(role);
		for (String id : ids) {
			User u = userService.get(id);
			boolean wasAdmin = u.isAdmin();
			if (wasAdmin == admin) continue;
			if (!admin) requireAnotherActiveAdmin(u, "error.user.cannotRemoveLastAdmin");
			// Only the admin role moves; an organisation admin stays one.
			Set<Role> roles = new java.util.HashSet<>(u.getRoles() == null ? Set.of() : u.getRoles());
			roles.add(Role.MEMBER);
			if (admin) roles.add(Role.ADMIN); else roles.remove(Role.ADMIN);
			u.setRoles(roles);
			User saved = users.save(u);
			notifications.notifyRolesChanged(saved);
			audit.event(AuditAction.USER_ROLE_CHANGED).actor(actingAdmin()).target(saved)
					.meta("from", wasAdmin ? "ADMIN" : "USER")
					.meta("to", admin ? "ADMIN" : "USER").log();
		}
	}

	/**
	 * Gives people a role an administrator hands out besides the admin role, or takes it
	 * away: {@link Role#ORG_ADMIN} or {@link Role#MODERATOR}. Both are independent of the admin
	 * role in both directions: an administrator does not hold one by being an administrator,
	 * and neither opens the admin area.
	 *
	 * <p>Nobody hands one to themselves: the roles are separate so that running the platform
	 * neither opens people's working time nor puts the reports about everybody in the same
	 * hands, and one click would undo that. The last active holder keeps the role, or what
	 * it decides would reach nobody. Every refusal comes before the first write, so a
	 * selection changes whole or not at all.
	 */
	public void setPlatformRole(List<String> ids, Role role, boolean grant) {
		if (role != Role.ORG_ADMIN && role != Role.MODERATOR) {
			throw new IllegalArgumentException("Not a delegated role: " + role);
		}
		String actingId = currentUser.requireId();
		List<User> changing = ids.stream().distinct().map(userService::get)
				.filter(u -> holds(u, role) != grant).toList();
		for (User u : changing) {
			if (grant && u.getId().equals(actingId)) {
				throw ApiException.badRequest(role == Role.ORG_ADMIN ? "error.user.cannotGrantOwnOrgRole"
						: "error.user.cannotGrantOwnModeratorRole");
			}
		}
		if (!grant && !changing.isEmpty()) {
			long remaining = users.countByRolesContainingAndActiveIsTrue(role)
					- changing.stream().filter(User::isActive).count();
			if (remaining < 1) {
				throw ApiException.conflict(role == Role.ORG_ADMIN ? "error.user.cannotRemoveLastOrgAdmin"
						: "error.user.cannotRemoveLastModerator");
			}
		}
		List<User> holders = users.findByRolesContainingAndActiveIsTrue(role);
		User actor = actingAdmin();
		for (User u : changing) {
			User saved = changeRole(u, role, grant, actor, null);
			// The people who already hold the role learn who joins or leaves it; the
			// record alone would only be found by someone looking.
			notifications.notifyHoldersOfRoleChange(role, holders, saved);
		}
	}

	/**
	 * Gives or takes [role]: the account, the record and the person's own notice. Shared with
	 * the one-time hand-overs, so a grant looks the same in the log whichever way it came.
	 *
	 * @param actor  who acted, or null for the system
	 * @param reason why, when it was not a person's decision (e.g. {@code migration})
	 */
	public User changeRole(User user, Role role, boolean grant, User actor, String reason) {
		Set<Role> roles = new java.util.HashSet<>(user.getRoles() == null ? Set.of() : user.getRoles());
		roles.add(Role.MEMBER);
		if (grant) roles.add(role); else roles.remove(role);
		user.setRoles(roles);
		User saved = users.save(user);
		if (saved.isActive()) {
			notifications.notifyRoleChanged(saved, role, "migration".equals(reason));
		}
		var entry = actor != null ? audit.event(AuditAction.USER_ROLE_CHANGED).actor(actor)
				: audit.event(AuditAction.USER_ROLE_CHANGED).actor(null, "Hinata");
		entry = entry.target(saved).meta("role", role.name())
				.meta("from", String.valueOf(!grant)).meta("to", String.valueOf(grant));
		if (reason != null) entry = entry.meta("reason", reason);
		entry.log();
		return saved;
	}

	private static boolean holds(User user, Role role) {
		return user.getRoles() != null && user.getRoles().contains(role);
	}


	// --- Lifecycle: credentials & sessions -----------------------------------

	public void sendPasswordReset(List<String> ids) {
		for (String id : ids) {
			User u = userService.get(id);
			if (u.isSso()) throw ApiException.badRequest("error.me.passwordManagedByProvider");
			if (u.isInvitePending()) continue;
			if (u.emailChangedByAdminWithinADay(Instant.now())) {
				throw ApiException.conflict("error.user.resetAfterEmailChange");
			}
			String secret = randomToken();
			u.setPasswordResetTokenHash(passwordEncoder.encode(secret));
			u.setPasswordResetExpiresAt(Instant.now().plus(RESET_TTL_MINUTES, ChronoUnit.MINUTES));
			users.save(u);
			accountMail.sendPasswordReset(u, gateway.relayLink("/reset-password", u.getId() + "." + secret));
			audit.event(AuditAction.USER_PASSWORD_RESET_SENT).actor(actingAdmin()).target(u).log();
		}
	}

	public void revokeSessions(List<String> ids) {
		for (String id : ids) {
			User u = userService.get(id);
			sessions.revokeAll(u.getId());
			audit.event(AuditAction.USER_SESSIONS_REVOKED).actor(actingAdmin()).target(u).log();
		}
	}

	/**
	 * Undoes the account's binding to its SSO identity (HIN-179), for a person whose key at
	 * the provider changed and who no longer gets in. The next SSO sign-in with the account's
	 * address may bind it again, so this is a way into the account: recorded with the identity
	 * it was bound to, whatever the audit settings say. Its sessions end with it, so whoever was
	 * signed in through that identity is not anymore.
	 */
	public void unlinkSso(String id) {
		User u = userService.get(id);
		SsoLink link = u.getSsoLink();
		if (link == null) {
			return;
		}
		ssoAccounts.unlink(u);
		sessions.revokeAll(u.getId());
		audit.event(AuditAction.USER_SSO_LINK_REMOVED).actor(actingAdmin()).target(u)
				.meta("registration", link.provider()).meta("issuer", link.issuer())
				.meta("subject", link.subject()).log();
	}

	// --- Edit details / delete ----------------------------------------------

	public AdminUserResponse updateDetails(String id, String displayName, String title, String email) {
		User u = userService.get(id);
		textCheck.require(
				TextCheck.Entry.ifChanged(TextField.DISPLAY_NAME, displayName == null ? null : displayName.trim(),
						u.getDisplayName()),
				TextCheck.Entry.ifChanged(TextField.POSITION, title == null ? null : title.trim(), u.getTitle()));
		if (displayName != null) u.setDisplayName(displayName.trim());
		if (title != null) u.setTitle(title.trim());
		if (email != null && !email.equalsIgnoreCase(u.getEmail())) {
			if (u.isSso()) throw ApiException.badRequest("error.user.emailManagedByProvider");
			// The own address changes in the account, where the change is confirmed (HP-69):
			// an administrator's session alone must not move its own mailbox.
			if (u.getId().equals(currentUser.requireId())) {
				throw ApiException.badRequest("error.user.cannotChangeOwnEmailHere");
			}
			String normalized = email.trim().toLowerCase(Locale.ROOT);
			if (users.existsByEmailIgnoreCase(normalized)) {
				throw ApiException.conflict("error.user.emailInUse");
			}
			String previous = u.getEmail();
			u.setEmail(normalized);
			u.setEmailChangedByAdminAt(Instant.now());
			audit.event(AuditAction.USER_EMAIL_CHANGED).actor(actingAdmin()).target(u)
					.meta("from", previous).meta("to", normalized).log();
			// The old address is the one the person still reads: it is told, with a
			// way back through the administrators, before anything reaches the new one.
			notifications.notifyEmailChangedByAdmin(u, previous);
		}
		return toResponse(users.save(u));
	}

	public void delete(List<String> ids) {
		for (String id : ids) {
			User u = userService.get(id);
			if (u.getId().equals(currentUser.requireId())) {
				throw ApiException.badRequest("error.user.cannotDeleteSelf");
			}
			if (u.isAdmin()) requireAnotherActiveAdmin(u, "error.user.cannotDeleteLastAdmin");
			userService.requireAnotherActiveHolderOfEachRole(u);
			notifications.notifyAccountDeleted(u);
			audit.event(AuditAction.USER_DELETED).actor(actingAdmin()).target(u)
					.meta("email", u.getEmail()).log();
			// Signed out everywhere before the account goes, as when people delete their own (HIN-172).
			sessions.revokeAll(u.getId());
			userService.delete(u);
		}
	}

	/** The administrator performing the current action, for audit attribution. */
	private User actingAdmin() {
		return users.findById(currentUser.requireId()).orElse(null);
	}

	// --- Mapping / helpers ---------------------------------------------------

	/** Single-user projection for the admin board (e.g. an approval deep-link). */
	public AdminUserResponse getOne(String id) {
		return toResponse(userService.get(id));
	}

	public AdminUserResponse toResponse(User u) {
		return toResponse(u, SessionService.Activity.of(sessions.list(u.getId())));
	}

	private AdminUserResponse toResponse(User u, SessionService.Activity activity) {
		return new AdminUserResponse(u.getId(), u.getDisplayName(), u.getUsername(), u.getEmail(),
				u.getAvatarUrl(), u.getTitle(), u.getPronouns(), effectiveRole(u),
				u.getOrigin().name(), status(u), u.isTotpEnabled(), u.isSso(), activity.sessions(),
				activity.lastActive(), u.getInvitedAt(), u.getInvitedBy(), u.getJoinedAt(), u.isOrgAdmin(),
				u.getSsoLink() != null, u.isModerator(), u.isSuspended(),
				u.isSuspended() ? u.getSuspension().until() : null,
				u.getSocialLinks().stream()
						.map(link -> new AdminUserResponse.SocialLinkView(link.provider(), link.linkedAt()))
						.toList(),
				u.createdWith(), u.getCreatedAt());
	}

	private static SessionService.Activity activityOf(Map<String, SessionService.Activity> activity, User u) {
		return activity.getOrDefault(u.getId(), SessionService.Activity.NONE);
	}

	/**
	 * Where an account came from, as the list filters and sorts it: {@code APPLE} or
	 * {@code GOOGLE} for one a social sign-in made, otherwise its origin.
	 */
	static String source(User u) {
		String created = u.createdWith();
		return created != null ? created.toUpperCase(Locale.ROOT) : u.getOrigin().name();
	}

	private String effectiveRole(User u) {
		return u.isAdmin() ? "ADMIN" : "USER";
	}

	/** The list's role filter: {@code ADMIN} or {@code USER} as shown, or {@code MODERATOR}. */
	private boolean hasListedRole(User u, String role) {
		return "MODERATOR".equalsIgnoreCase(role) ? u.isModerator() : role.equalsIgnoreCase(effectiveRole(u));
	}

	private String status(User u) {
		if (u.isInvitePending()) return "INVITED";
		if (u.isPendingApproval()) return "PENDING";
		return u.isActive() ? "ACTIVE" : "DISABLED";
	}

	private void requireAnotherActiveAdmin(User user, String messageKey) {
		if (users.countByRolesContainingAndActiveIsTrueAndIdNot(Role.ADMIN, user.getId()) == 0) {
			throw ApiException.conflict(messageKey);
		}
	}

	private String inviteUrl(String userId, String secret) {
		return gateway.relayLink("/invite", userId + "." + secret);
	}

	/** Title-cases the local part of an email as a friendly placeholder name. */
	static String deriveName(String email) {
		String local = email.contains("@") ? email.substring(0, email.indexOf('@')) : email;
		String[] parts = local.split("[._-]+");
		StringBuilder out = new StringBuilder();
		for (String p : parts) {
			if (p.isEmpty()) continue;
			if (out.length() > 0) out.append(' ');
			out.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
		}
		return out.length() == 0 ? local : out.toString();
	}

	private static String randomToken() {
		byte[] buf = new byte[32];
		RANDOM.nextBytes(buf);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
	}

	private static boolean contains(String haystack, String needle) {
		return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(needle);
	}

	private static String safe(String s) {
		return s == null ? "" : s.toLowerCase(Locale.ROOT);
	}

	private static Instant orEpoch(Instant t) {
		return t == null ? Instant.EPOCH : t;
	}
}
