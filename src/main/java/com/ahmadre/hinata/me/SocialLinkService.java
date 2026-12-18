package com.ahmadre.hinata.me;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.auth.social.AppleTokens;
import com.ahmadre.hinata.auth.social.SocialAvailability;
import com.ahmadre.hinata.auth.social.SocialLinkCodes;
import com.ahmadre.hinata.auth.social.SocialLinkPledge;
import com.ahmadre.hinata.auth.social.SocialLinkPledges;
import com.ahmadre.hinata.auth.social.SocialProfile;
import com.ahmadre.hinata.auth.social.SocialVerification;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.common.UserWords;
import com.ahmadre.hinata.me.AccountConfirmation.Confirmation;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.user.SocialAccounts;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Linking Apple or Google from inside an account, and letting go of one (HP-24, SPEC 6.5).
 *
 * <p>A link binds a new way into the account, so it asks for what the account already has: its
 * password, or a code from its authenticator or a recovery code. An account that has neither, one
 * made by Apple or Google, sets a password first. SSO accounts are the directory's and link
 * nothing. Letting go is refused where it would leave the account without a way in.
 */
@Service
public class SocialLinkService {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SocialLinkService.class);

	private final UserRepository users;
	private final SocialAccounts accounts;
	private final SocialVerification verification;
	private final SocialLinkCodes linkCodes;
	private final SocialAvailability availability;
	private final AppleTokens appleTokens;
	private final AccountConfirmation confirmations;
	private final AuditService audit;
	private final NotificationService notifications;
	private final UserWords words;
	private final SocialLinkPledges pledges;

	public SocialLinkService(UserRepository users, SocialAccounts accounts, SocialVerification verification,
			SocialLinkCodes linkCodes, SocialAvailability availability, AppleTokens appleTokens,
			AccountConfirmation confirmations, AuditService audit, NotificationService notifications,
			UserWords words, SocialLinkPledges pledges) {
		this.pledges = pledges;
		this.users = users;
		this.accounts = accounts;
		this.verification = verification;
		this.linkCodes = linkCodes;
		this.availability = availability;
		this.appleTokens = appleTokens;
		this.confirmations = confirmations;
		this.audit = audit;
		this.notifications = notifications;
		this.words = words;
	}

	/** An ID token from Apple's or Google's own sheet, as for the native sign-in. */
	public record NativeToken(String idToken, String authorizationCode, String nonce, String name) {
	}

	public record Link(String provider, Instant linkedAt) {
	}

	/**
	 * The account's links, whether it has a password (without one, the last link cannot go), and
	 * the providers it could link now.
	 */
	public record Status(List<Link> links, boolean passwordSet, List<String> offered) {
	}

	public Status status(User user) {
		List<Link> links = user.getSocialLinks().stream().map(link -> new Link(link.provider(), link.linkedAt()))
				.toList();
		List<String> offered = user.isDirectoryBound() ? List.of() : availability.offered();
		return new Status(links, user.hasPassword(), offered);
	}

	/** Links [provider] with a token from the app's own sheet. */
	public Status linkNatively(User user, String provider, NativeToken token, Confirmation confirmation) {
		mayLink(user);
		verification.requireOffered(provider);
		String method = confirmations.requireOffered(user, confirmation, AccountConfirmation.Step.LINK);
		SocialProfile profile = verification.checked(provider, token.idToken(), token.authorizationCode(),
				token.nonce(), token.name());
		return bind(user, profile, confirmation, method);
	}

	/**
	 * Links the provider a browser sign-in started with {@code link=1} came back with. The code
	 * carries only the checked profile: it binds nothing without this account's bearer, the
	 * verifier of the challenge it was issued for, and the confirmation.
	 */
	public Status completeLink(User user, String code, String verifier, Confirmation confirmation) {
		mayLink(user);
		String method = confirmations.requireOffered(user, confirmation, AccountConfirmation.Step.LINK);
		SocialProfile profile = linkCodes.redeem(code, verifier)
				.orElseThrow(() -> ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.linkCodeInvalid"));
		verification.requireOffered(profile.provider());
		return bind(user, profile, confirmation, method);
	}

	/**
	 * What came of a pledge carried into a sign-in (HP-71): the provider now linked, or, with no
	 * provider, the reason nothing was, as the apps know it.
	 */
	public record PledgeOutcome(String provider, String refusal) {

		static PledgeOutcome linked(String provider) {
			return new PledgeOutcome(provider, null);
		}

		static PledgeOutcome refused(String provider, String refusal) {
			return new PledgeOutcome(provider, refusal);
		}
	}

	/**
	 * Spends the pledge behind [code] for [user] without linking, for a sign-in the account's own
	 * password did not begin (HP-71, HP-78): recorded and its grant let go as any refused pledge,
	 * so a later sign-in cannot take it up again.
	 */
	public PledgeOutcome refusePledge(User user, String code, String verifier, String refusal) {
		Optional<SocialLinkPledge> taken = pledges.take(code, verifier, user.getId());
		if (taken.isEmpty()) {
			return PledgeOutcome.refused(null, refusal);
		}
		SocialProfile profile = taken.get().profile();
		if (heldBy(user, profile)) {
			appleTokens.keep(user.getId(), profile);
		} else {
			appleTokens.discard(profile);
		}
		audit.event(AuditAction.SOCIAL_REFUSED).actor(user)
				.meta("provider", profile.provider())
				.meta("reason", "pledge." + refusal)
				.log();
		return PledgeOutcome.refused(profile.provider(), refusal);
	}

	/**
	 * Redeems the pledge behind [code] for [user], who has just signed in with the account's own
	 * factors, the second step included (HP-71), on the app holding [verifier], the verifier behind
	 * the challenge the refused sign-in started with. The pledge is spent whatever comes of it; it
	 * links only the account it was made for, only while it counts, only while the provider is
	 * offered and only a subject no other account holds.
	 */
	public PledgeOutcome redeemPledge(User user, String code, String verifier) {
		Optional<SocialLinkPledge> taken = pledges.take(code, verifier, user.getId());
		if (taken.isEmpty()) {
			return PledgeOutcome.refused(null, "expired");
		}
		SocialLinkPledge pledge = taken.get();
		SocialProfile profile = pledge.profile();
		String provider = profile.provider();
		String refusal = pledgeRefusal(reloaded(user), profile);
		if (refusal == null) {
			switch (accounts.link(user, profile)) {
				case ALREADY_LINKED -> refusal = "alreadyLinked";
				case LINKED_ELSEWHERE -> refusal = "linkedElsewhere";
				case LINKED -> {
					// Below.
				}
			}
		}
		if (refusal != null) {
			if (heldBy(user, profile)) {
				// The account holds this subject already, linked meanwhile from elsewhere: the grant
				// stays with it, as it does for a link made again from the account.
				appleTokens.keep(user.getId(), profile);
			} else {
				appleTokens.discard(profile);
			}
			audit.event(AuditAction.SOCIAL_REFUSED).actor(user)
					.meta("provider", provider)
					.meta("reason", "pledge." + refusal)
					.log();
			return PledgeOutcome.refused(provider, refusal);
		}
		// Linked: what follows must not report it otherwise.
		try {
			appleTokens.keep(user.getId(), profile);
			audit.event(AuditAction.SOCIAL_LINKED).actor(user).meta("provider", provider).meta("via", "signIn")
					.log();
			notifications.notifySecurityAlert(user, words.of(user, "notify.security.socialLinked.title"),
					words.of(user, "notify.security.socialLinked.body", providerName(provider)));
		} catch (RuntimeException failed) {
			log.warn("After linking from the sign-in: {}", failed.getClass().getSimpleName());
		}
		return PledgeOutcome.linked(provider);
	}

	/** Whether [user] is the account that holds [profile]'s subject. */
	private boolean heldBy(User user, SocialProfile profile) {
		return users.findBySocialLink(profile.provider(), profile.subject())
				.map(holder -> holder.getId().equals(user.getId())).orElse(false);
	}

	/** Why [profile] may not be linked to [user] now, or null. */
	private String pledgeRefusal(User user, SocialProfile profile) {
		if (user.isDirectoryBound()) {
			return "linkNotAllowed";
		}
		if (!verification.isOffered(profile.provider())) {
			return "notOffered";
		}
		Optional<User> holder = users.findBySocialLink(profile.provider(), profile.subject());
		if (holder.isPresent()) {
			return holder.get().getId().equals(user.getId()) ? "alreadyLinked" : "linkedElsewhere";
		}
		return user.hasSocialLink(profile.provider()) ? "alreadyLinked" : null;
	}

	/** Lets go of [provider]; Apple is asked to forget the grant. */
	public Status unlink(User user, String provider) {
		if (!SocialVerification.PROVIDERS.contains(provider)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "error.sso.unknownProvider");
		}
		switch (accounts.unlink(user, provider)) {
			case NOT_LINKED -> throw ApiException.refusal(HttpStatus.NOT_FOUND, "error.social.notLinked",
					Map.of("provider", provider));
			case LAST_WAY_IN -> throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.lastWayIn",
					Map.of("provider", provider));
			case UNLINKED -> {
				// Below.
			}
		}
		// Recorded and told first: the link is gone whatever Apple says next.
		audit.event(AuditAction.SOCIAL_UNLINKED).actor(user).meta("provider", provider).log();
		notifications.notifySecurityAlert(user, words.of(user, "notify.security.socialUnlinked.title"),
				words.of(user, "notify.security.socialUnlinked.body", providerName(provider)));
		if (SocialAvailability.APPLE.equals(provider)) {
			appleTokens.revokeAll(user.getId());
		}
		return status(reloaded(user));
	}

	private Status bind(User user, SocialProfile profile, Confirmation confirmation, String method) {
		String provider = profile.provider();
		// Decided before the confirmation, so a recovery code is not spent on a link that cannot be.
		Optional<User> holder = users.findBySocialLink(provider, profile.subject());
		if (holder.isPresent() && !holder.get().getId().equals(user.getId())) {
			throw linkedElsewhere(provider);
		}
		if (holder.isPresent()) {
			// The same subject again: the grant Apple just gave is the newer one.
			appleTokens.keep(user.getId(), profile);
			throw alreadyLinked(provider);
		}
		if (user.hasSocialLink(provider)) {
			// Another subject at the same provider: no account will hold this grant.
			appleTokens.discard(profile);
			throw alreadyLinked(provider);
		}
		try {
			confirm(user, confirmation, method, provider);
		} catch (ApiException refused) {
			// No account holds this subject, and this one does not get it: let go of the grant.
			appleTokens.discard(profile);
			throw refused;
		}
		switch (accounts.link(user, profile)) {
			case ALREADY_LINKED -> throw alreadyLinked(provider);
			case LINKED_ELSEWHERE -> throw linkedElsewhere(provider);
			case LINKED -> {
				// Below.
			}
		}
		appleTokens.keep(user.getId(), profile);
		audit.event(AuditAction.SOCIAL_LINKED).actor(user).meta("provider", provider).log();
		notifications.notifySecurityAlert(user, words.of(user, "notify.security.socialLinked.title"),
				words.of(user, "notify.security.socialLinked.body", providerName(provider)));
		return status(reloaded(user));
	}

	/** Accounts a directory decides about link nothing. */
	private static void mayLink(User user) {
		if (user.isDirectoryBound()) {
			throw ApiException.refusal(HttpStatus.FORBIDDEN, "error.social.linkNotAllowed");
		}
	}

	private void confirm(User user, Confirmation confirmation, String method, String provider) {
		if (!confirmations.verify(user, confirmation, method)) {
			audit.event(AuditAction.SOCIAL_REFUSED).actor(user)
					.meta("provider", provider)
					.meta("reason", "confirmationFailed")
					.log();
			throw ApiException.refusal(HttpStatus.FORBIDDEN, "error.social.confirmationFailed");
		}
	}

	private User reloaded(User user) {
		return users.findById(user.getId()).orElse(user);
	}

	private static ApiException alreadyLinked(String provider) {
		return ApiException.refusal(HttpStatus.CONFLICT, "error.social.alreadyLinked", Map.of("provider", provider));
	}

	private static ApiException linkedElsewhere(String provider) {
		return ApiException.refusal(HttpStatus.CONFLICT, "error.social.linkedElsewhere", Map.of("provider", provider));
	}

	/** The name the person knows the provider by: a brand, the same in every language. */
	private static String providerName(String provider) {
		return SocialAvailability.APPLE.equals(provider) ? "Apple" : "Google";
	}
}
