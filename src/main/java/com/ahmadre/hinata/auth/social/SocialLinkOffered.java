package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.auth.SignInRefusal;
import com.ahmadre.hinata.auth.SignInRefusedException;
import com.ahmadre.hinata.user.User;

/**
 * A sign-in with Apple or Google refused because its address belongs to an account it is not
 * linked to, with what the person can do about it (HP-71): sign in to that account with its own
 * factors and carry [pledge] along, or, where that cannot link anything, why not ([blocker], a
 * message key). Exactly one of the two is set.
 */
public class SocialLinkOffered extends SignInRefusedException {

	private final transient String pledge;
	private final transient String blocker;

	SocialLinkOffered(User account, String pledge, String blocker) {
		super(SignInRefusal.SSO_ACCOUNT_NOT_LINKED, account);
		this.pledge = pledge;
		this.blocker = blocker;
	}

	/** The code to carry into the password sign-in, or null. */
	public String pledge() {
		return pledge;
	}

	/** The message key saying why no link is offered, or null. */
	public String blocker() {
		return blocker;
	}

	/** The blocker as the browser path names it to the apps, or null. */
	public String blockerReason() {
		if (blocker == null) {
			return null;
		}
		return blocker.substring(blocker.lastIndexOf('.') + 1);
	}
}
