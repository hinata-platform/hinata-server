package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.auth.SignInRefusal;
import com.ahmadre.hinata.auth.sso.SsoHandoffService;
import com.ahmadre.hinata.auth.SignInRefusedException;
import com.ahmadre.hinata.auth.TokenService;
import com.ahmadre.hinata.me.RefreshSession;
import com.ahmadre.hinata.me.SessionService;
import com.ahmadre.hinata.user.SocialAccounts;
import com.ahmadre.hinata.user.User;
import org.springframework.stereotype.Service;

/**
 * What a sign-in with Apple or Google ends in, on either path: the account, and a session with its
 * token pair, or, where the account has two-factor sign-in, only the token for the second step
 * (SPEC 6.7 point 4). Every outcome is recorded.
 */
@Service
public class SocialSignIn {

	/** The account and either [tokens] or [mfaToken]. */
	public record Result(User user, TokenService.TokenPair tokens, String mfaToken) {
	}

	private final SocialAccounts accounts;
	private final SessionService sessions;
	private final TokenService tokens;
	private final AuditService audit;
	private final AppleTokens appleTokens;
	private final SocialLinkPledges pledges;
	private final com.ahmadre.hinata.auth.AuthPolicy authPolicy;

	public SocialSignIn(SocialAccounts accounts, SessionService sessions, TokenService tokens, AuditService audit,
			AppleTokens appleTokens, SocialLinkPledges pledges, com.ahmadre.hinata.auth.AuthPolicy authPolicy) {
		this.pledges = pledges;
		this.authPolicy = authPolicy;
		this.accounts = accounts;
		this.sessions = sessions;
		this.tokens = tokens;
		this.audit = audit;
		this.appleTokens = appleTokens;
	}

	/**
	 * Signs in with [profile], completing [invitation] where the sign-in started from one.
	 * [linkChallenge] is the S256 challenge of the app that started it: a link offered when the
	 * address is another account's is bound to it (HP-71), and none is offered without it.
	 *
	 * @throws SignInRefusedException as {@link SocialAccounts#signIn}, after recording it
	 */
	public Result signIn(SocialProfile profile, User invitation, String linkChallenge, String ip,
			String userAgent) {
		User user;
		try {
			user = accounts.signIn(profile, invitation);
		} catch (SignInRefusedException refused) {
			SignInRefusedException told = offered(refused, profile, linkChallenge);
			// An account bound to this subject that may not come in yet, such as one waiting for
			// approval, keeps Apple's grant too, so deleting it lets go of Apple.
			if (refused.account() != null && refused.account().hasSocialLink(profile.provider())) {
				appleTokens.keep(refused.account().getId(), profile);
			} else if (!(told instanceof SocialLinkOffered offer && offer.pledge() != null)) {
				// No account holds this subject, and no pledge does: nothing here would ever let
				// go of the grant.
				appleTokens.discard(profile);
			}
			refused(profile, told, ip, userAgent);
			throw told;
		}
		appleTokens.keep(user.getId(), profile);
		if (user.isTotpEnabled()) {
			// The session starts once the second step is done; that records the sign-in as well.
			audit.event(AuditAction.SOCIAL_SIGN_IN).actor(user).ip(ip).userAgent(userAgent)
					.meta("provider", profile.provider()).meta("mfa", "required").log();
			return new Result(user, null, tokens.issueMfaChallenge(user, false));
		}
		RefreshSession session = sessions.start(user, ip, userAgent, false);
		TokenService.TokenPair pair = tokens.issue(user, session.getId());
		audit.event(AuditAction.SOCIAL_SIGN_IN).actor(user).ip(ip).userAgent(userAgent)
				.meta("provider", profile.provider()).log();
		return new Result(user, pair, null);
	}

	/**
	 * [refused] with the link it offers (HP-71), where the address belongs to an account this
	 * subject could be linked to: a pledge for an account that signs in with a password, or why
	 * there is none. Anything else unchanged, and so is an offer of a pledge to an app that sent no
	 * challenge to bind it to.
	 */
	private SignInRefusedException offered(SignInRefusedException refused, SocialProfile profile,
			String linkChallenge) {
		User account = refused.account();
		if (refused.refusal() != SignInRefusal.SSO_ACCOUNT_NOT_LINKED || account == null
				|| account.hasSocialLink(profile.provider())) {
			return refused;
		}
		if (account.isDirectoryBound()) {
			return new SocialLinkOffered(account, null, "error.social.linkNotAllowed");
		}
		// The pledge is taken back only with the account's own password, which needs local
		// sign-in.
		if (!account.hasPassword() || !authPolicy.localAuthEnabled()) {
			return new SocialLinkOffered(account, null, "error.social.confirmationUnavailable");
		}
		if (!SsoHandoffService.isChallenge(linkChallenge)) {
			return refused;
		}
		try {
			return new SocialLinkOffered(account, pledges.issue(account.getId(), profile, linkChallenge), null);
		} catch (RuntimeException failed) {
			// No pledge holds the grant then; the refusal stands as it came, and the grant goes.
			return refused;
		}
	}

	/**
	 * Records a refused sign-in. The account found stands as the actor; where there is none the
	 * person may be named as, the address Apple or Google sent stands in for it.
	 */
	private void refused(SocialProfile profile, SignInRefusedException refused, String ip, String userAgent) {
		var entry = audit.event(AuditAction.SOCIAL_REFUSED).ip(ip).userAgent(userAgent)
				.meta("reason", refused.recorded().reason())
				.meta("provider", profile.provider());
		if (refused instanceof SocialLinkOffered offer) {
			entry.meta("link", offer.pledge() != null ? "offered" : offer.blockerReason());
		}
		if (refused.account() != null) {
			entry.actor(refused.account());
		} else {
			entry.actor(null, profile.email());
		}
		entry.log();
	}
}
