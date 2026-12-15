package com.ahmadre.hinata.auth.social;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * One sign-in with Apple or Google on the browser path (SPEC 6.7 point 7), from its start to the
 * one callback that uses it up. Its id travels to Connect inside the signed {@code state}; what
 * the callback needs, the app that started it and where it returns, stays here.
 *
 * <p>Valid for {@link #LIFETIME_SECONDS}. Kept a while longer, marked used: a second callback (a
 * reload, the back button) still finds out where its app is and is told so there.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document("social_flows")
public class SocialFlow {

	/** How long a sign-in may take from the start to the callback. */
	public static final long LIFETIME_SECONDS = 600;

	@Id
	private String id;

	/** {@code apple} or {@code google}. */
	private String provider;

	/** The S256 challenge of the app that started it; the code it gets back is bound to it. */
	private String challenge;

	/** The web app's origin to return to, or null for a native app and its deep link. */
	private String returnOrigin;

	/**
	 * The invitation the sign-in was started from, by its account and the hash of its token: the
	 * token itself is a secret and stays out of this collection.
	 */
	private String invitedUserId;
	private String inviteTokenHash;

	/** Started from inside an account, to link Apple or Google there (SPEC 6.7 point 2). */
	private boolean link;

	/**
	 * Gone soon after its {@link #LIFETIME_SECONDS}: a flow anyone can start without signing in
	 * takes no more room than it must. Past its lifetime the callback still finds it until MongoDB
	 * removes it, and answers {@code expired} rather than {@code invalidState}.
	 */
	@Indexed(expireAfter = "1200s")
	private Instant createdAt;

	/** When the callback used it up; null until then. */
	private Instant usedAt;

	/** Whether it was started more than {@link #LIFETIME_SECONDS} before [now]. */
	public boolean expiredAt(Instant now) {
		return createdAt == null || createdAt.plusSeconds(LIFETIME_SECONDS).isBefore(now);
	}
}
