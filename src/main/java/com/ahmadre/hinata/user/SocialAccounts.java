package com.ahmadre.hinata.user;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.auth.AccountAdmission;
import com.ahmadre.hinata.auth.SignInRefusal;
import com.ahmadre.hinata.auth.SignInRefusedException;
import com.ahmadre.hinata.auth.social.SocialAvailability;
import com.ahmadre.hinata.auth.social.SocialProfile;
import com.ahmadre.hinata.common.Languages;
import com.ahmadre.hinata.richtext.TextCheck;
import com.ahmadre.hinata.richtext.TextField;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Which account a sign-in with Apple or Google enters (HP-24, SPEC 6.5), created on the first.
 *
 * <p>Only the subject Connect derives for this server finds an account; the address never does,
 * not even while local sign-in is off, where an SSO sign-in may still bind by address
 * ({@link SsoAccounts}). An address that belongs to an account already is refused: the way into
 * that account is to link Apple or Google from inside it. An invitation the sign-in was started
 * from leads into its own account, as with SSO. A new account is a local one without a password;
 * its owner may set one through "forgot password", and nothing ever asks for one.
 */
@Service
public class SocialAccounts {

	/** The field of {@link User#getSocialLinks()}, for the targeted writes below. */
	static final String SOCIAL_LINKS = "socialLinks";
	private static final String RELAY_DOMAIN = "@privaterelay.appleid.com";

	private final UserRepository users;
	private final MongoTemplate mongo;
	private final UserService userService;
	private final AccountAdmission admission;
	private final AuditService audit;
	private final TextCheck textCheck;
	private final MessageSource messages;

	public SocialAccounts(UserRepository users, MongoTemplate mongo, UserService userService,
			AccountAdmission admission, AuditService audit, TextCheck textCheck, MessageSource messages) {
		this.users = users;
		this.mongo = mongo;
		this.userService = userService;
		this.admission = admission;
		this.audit = audit;
		this.textCheck = textCheck;
		this.messages = messages;
	}

	/** Whether [email] is an address at Apple's private relay, which takes mail only from registered senders. */
	public static boolean isRelayAddress(String email) {
		return email != null && email.toLowerCase(Locale.ROOT).endsWith(RELAY_DOMAIN);
	}

	/**
	 * The account [profile] enters, bound to it if the sign-in was started from [invitation], or
	 * new.
	 *
	 * @throws SignInRefusedException when the address belongs to another account, when Google calls
	 *         it unconfirmed or there is none, or when the account's state keeps it out
	 */
	public User signIn(SocialProfile profile, User invitation) {
		return signIn(profile, invitation, true);
	}

	private User signIn(SocialProfile profile, User invitation, boolean mayRetry) {
		Optional<User> bound = boundAccount(profile);
		if (bound.isPresent()) {
			return admit(bound.get());
		}
		if (invitation != null) {
			return join(invitation, profile);
		}
		if (!isAddress(profile.email())) {
			throw new SignInRefusedException(SignInRefusal.SSO_NO_EMAIL, null);
		}
		// Both say per address whether it is confirmed. Apple confirms every Apple Account's
		// address and its relay addresses, but not always those of managed accounts.
		if (!profile.emailVerified()) {
			throw new SignInRefusedException(SignInRefusal.SSO_EMAIL_NOT_VERIFIED, null);
		}
		Optional<User> sameAddress = users.findByEmailIgnoreCase(profile.email());
		if (sameAddress.isPresent()) {
			// Never linked by the address alone (HP-71): the account is named so its owner can be
			// offered the link after signing in with its own factors, unless it is bound to another
			// subject at this provider already, which no sign-in can change.
			User account = sameAddress.get();
			throw new SignInRefusedException(SignInRefusal.SSO_ACCOUNT_NOT_LINKED,
					account.hasSocialLink(profile.provider()) ? null : account);
		}
		return create(profile, mayRetry);
	}

	/** What came of linking an account from inside it. */
	public enum Linked {
		LINKED,
		/** The account is bound to this provider already, to this or another subject. */
		ALREADY_LINKED,
		/** The subject belongs to another account. */
		LINKED_ELSEWHERE
	}

	/** What came of letting go of a provider. */
	public enum Unlinked {
		UNLINKED,
		NOT_LINKED,
		/** Without it the account would have no way in: no password and no other provider. */
		LAST_WAY_IN
	}

	/**
	 * Binds [account] to [profile]'s subject, once per provider and only while no other account
	 * holds the subject. The caller has confirmed that the owner asks for it.
	 */
	public Linked link(User account, SocialProfile profile) {
		Optional<User> holder = boundAccount(profile);
		if (holder.isPresent()) {
			return holder.get().getId().equals(account.getId()) ? Linked.ALREADY_LINKED : Linked.LINKED_ELSEWHERE;
		}
		Query unlinked = Query.query(Criteria.where("_id").is(account.getId())
				.and(SOCIAL_LINKS + ".provider").ne(profile.provider()));
		try {
			if (mongo.updateFirst(unlinked, new Update().push(SOCIAL_LINKS, linkOf(profile, Instant.now())), User.class)
					.getModifiedCount() == 1) {
				return Linked.LINKED;
			}
		} catch (DuplicateKeyException takenMeanwhile) {
			return Linked.LINKED_ELSEWHERE;
		}
		return Linked.ALREADY_LINKED;
	}

	/**
	 * Frees [account] from [provider], unless that would leave it without a way in: in one write,
	 * so two removals at once cannot both pass the check.
	 */
	public Unlinked unlink(User account, String provider) {
		Query query = Query.query(Criteria.where("_id").is(account.getId())
				.and(SOCIAL_LINKS + ".provider").is(provider))
				.addCriteria(new Criteria().orOperator(
						Criteria.where("passwordHash").nin(null, ""),
						Criteria.where(SOCIAL_LINKS + ".1").exists(true)));
		Update pull = new Update().pull(SOCIAL_LINKS, new org.bson.Document("provider", provider));
		if (mongo.updateFirst(query, pull, User.class).getModifiedCount() == 1) {
			return Unlinked.UNLINKED;
		}
		boolean linked = users.findById(account.getId()).map(found -> found.hasSocialLink(provider)).orElse(false);
		return linked ? Unlinked.LAST_WAY_IN : Unlinked.NOT_LINKED;
	}

	/** The link [profile] makes, as stored. */
	public static SsoLink linkOf(SocialProfile profile, Instant now) {
		return new SsoLink(profile.provider(), profile.issuer(), profile.subject(), now);
	}

	private Optional<User> boundAccount(SocialProfile profile) {
		return users.findBySocialLink(profile.provider(), profile.subject());
	}

	private static User admit(User account) {
		// An account the directory answers for signs in through the directory only, also where
		// Apple or Google were linked to it before that rule: the directory may have shut it.
		if (account.isDirectoryBound()) {
			throw new SignInRefusedException(SignInRefusal.SSO_ACCOUNT_NOT_LINKED, null);
		}
		Optional<SignInRefusal> refusal = SignInRefusal.of(account);
		if (refusal.isPresent()) {
			throw new SignInRefusedException(refusal.get(), account);
		}
		return account;
	}

	/**
	 * Completes [invitation] with this sign-in and binds the account: the invitation link proved
	 * the address Hinata has, Apple or Google who signs in. Only while it is still open as read, so
	 * a link followed twice joins once. The address stays the one invited, whatever Apple sends.
	 */
	private User join(User invitation, SocialProfile profile) {
		Instant now = Instant.now();
		Query open = Query.query(Criteria.where("_id").is(invitation.getId())
				.and("joinedAt").is(null)
				.and("inviteTokenHash").is(invitation.getInviteTokenHash())
				.and(SOCIAL_LINKS + ".provider").ne(profile.provider()));
		Update joined = new Update()
				.push(SOCIAL_LINKS, linkOf(profile, now))
				.set("joinedAt", now)
				.set("active", true)
				.set("emailVerified", true)
				.unset("inviteTokenHash")
				.unset("inviteExpiresAt");
		String lang = LocaleContextHolder.getLocale().getLanguage();
		if (Languages.SUPPORTED.contains(lang)) {
			joined.set("locale", lang);
		}
		if (!updated(open, joined)) {
			// The link was followed twice and the other sign-in joined first.
			return admit(boundAccount(profile).orElseThrow(
					() -> new SignInRefusedException(SignInRefusal.SSO_ACCOUNT_NOT_LINKED, null)));
		}
		User account = users.findById(invitation.getId()).orElseThrow();
		audit.event(AuditAction.SOCIAL_LINKED).actor(account)
				.meta("provider", profile.provider())
				.meta("invitation", "accepted")
				.log();
		userService.announceJoined(account);
		return account;
	}

	private User create(SocialProfile profile, boolean mayRetry) {
		String email = profile.email().strip().toLowerCase(Locale.ROOT);
		String username = userService.uniqueUsernameFrom(email);
		if (refused(username, TextField.USERNAME)) {
			username = userService.neutralUsername();
		}
		String displayName = displayName(profile, email);
		if (refused(displayName, TextField.DISPLAY_NAME)) {
			displayName = username;
		}
		User.UserBuilder builder = User.builder()
				.email(email)
				.username(username)
				.displayName(displayName)
				.roles(Set.of(Role.MEMBER))
				.origin(User.Origin.LOCAL)
				.emailVerified(true)
				.socialLinks(List.of(linkOf(profile, Instant.now())));
		String lang = LocaleContextHolder.getLocale().getLanguage();
		if (Languages.SUPPORTED.contains(lang)) {
			builder.locale(lang);
		}
		boolean waits = admission.firstSocialSignInWaits(profile.provider(), profile.hostedDomain());
		if (waits) {
			builder.active(false).awaitingApproval(true);
		}
		try {
			User created = users.save(builder.build());
			if (waits) {
				admission.requestApproval(created);
				throw new SignInRefusedException(SignInRefusal.PENDING_APPROVAL, created);
			}
			userService.announceJoined(created);
			return created;
		} catch (DuplicateKeyException createdMeanwhile) {
			// A second arrival of the same first sign-in, or the address or username taken in
			// that moment: one more pass decides afresh.
			Optional<User> created = boundAccount(profile);
			if (created.isPresent()) {
				return admit(created.get());
			}
			if (!mayRetry) {
				throw new SignInRefusedException(SignInRefusal.SSO_ACCOUNT_NOT_LINKED, null);
			}
			return signIn(profile, null, false);
		}
	}

	/**
	 * The name Apple or Google sent, else the part of the address before the {@code @}; for an
	 * Apple relay address, whose local part is random, a plain "Apple user". Its owner may change
	 * it; nothing asks (SPEC 6.7 point 10).
	 */
	private String displayName(SocialProfile profile, String email) {
		String name = profile.name() == null ? "" : profile.name().strip();
		if (!name.isEmpty()) {
			return name;
		}
		if (isRelayAddress(email)) {
			return messages.getMessage("user.social.appleUser", null, "Apple user", LocaleContextHolder.getLocale());
		}
		return email.substring(0, email.indexOf('@'));
	}

	/** Whether [update] changed the one account [query] matches; false where it would take a subject in use. */
	private boolean updated(Query query, Update update) {
		try {
			return mongo.updateFirst(query, update, User.class).getModifiedCount() == 1;
		} catch (DuplicateKeyException subjectTaken) {
			return false;
		}
	}

	private boolean refused(String text, TextField field) {
		return text != null && textCheck.verdict(text, field, null).blocked();
	}

	private static boolean isAddress(String email) {
		if (email == null) {
			return false;
		}
		int at = email.indexOf('@');
		return at > 0 && at < email.length() - 1 && email.chars().noneMatch(Character::isWhitespace);
	}
}
