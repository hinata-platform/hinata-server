package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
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

	public SocialSignIn(SocialAccounts accounts, SessionService sessions, TokenService tokens, AuditService audit) {
		this.accounts = accounts;
		this.sessions = sessions;
		this.tokens = tokens;
		this.audit = audit;
	}

	/**
	 * Signs in with [profile], completing [invitation] where the sign-in started from one.
	 *
	 * @throws SignInRefusedException as {@link SocialAccounts#signIn}, after recording it
	 */
	public Result signIn(SocialProfile profile, User invitation, String ip, String userAgent) {
		User user;
		try {
			user = accounts.signIn(profile, invitation);
		} catch (SignInRefusedException refused) {
			refused(profile, refused, ip, userAgent);
			throw refused;
		}
		if (user.isTotpEnabled()) {
			// The session starts once the second step is done; that records the sign-in as well.
			audit.event(AuditAction.SOCIAL_SIGN_IN).actor(user).ip(ip).userAgent(userAgent)
					.meta("provider", profile.provider()).meta("mfa", "required").log();
			return new Result(user, null, tokens.issueMfaChallenge(user));
		}
		RefreshSession session = sessions.start(user, ip, userAgent, false);
		TokenService.TokenPair pair = tokens.issue(user, session.getId());
		audit.event(AuditAction.SOCIAL_SIGN_IN).actor(user).ip(ip).userAgent(userAgent)
				.meta("provider", profile.provider()).log();
		return new Result(user, pair, null);
	}

	/**
	 * Records a refused sign-in. The account found stands as the actor; where there is none the
	 * person may be named as, the address Apple or Google sent stands in for it.
	 */
	private void refused(SocialProfile profile, SignInRefusedException refused, String ip, String userAgent) {
		var entry = audit.event(AuditAction.SOCIAL_REFUSED).ip(ip).userAgent(userAgent)
				.meta("reason", refused.recorded().reason())
				.meta("provider", profile.provider());
		if (refused.account() != null) {
			entry.actor(refused.account());
		} else {
			entry.actor(null, profile.email());
		}
		entry.log();
	}
}
