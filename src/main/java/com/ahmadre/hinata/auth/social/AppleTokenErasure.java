package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.user.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Lets go of Apple when an account is deleted, by its owner or by an administrator (App Store
 * Review Guideline 5.1.1(v), SPEC 6.6): its grants are revoked at Apple and dropped here. A revoke
 * Apple refuses is recorded by {@link AppleTokens}; the deletion has happened either way. Off the
 * request: a slow Connect must not hold up the deletion, nor an administrator deleting many.
 */
@Component
class AppleTokenErasure {

	private static final Logger log = LoggerFactory.getLogger(AppleTokenErasure.class);

	private final AppleTokens appleTokens;

	AppleTokenErasure(AppleTokens appleTokens) {
		this.appleTokens = appleTokens;
	}

	@Async
	@EventListener
	public void onUserDeleted(UserService.UserDeletedEvent event) {
		try {
			appleTokens.revokeAll(event.userId());
		} catch (RuntimeException ex) {
			// The account is already gone; a failure here must not turn a completed erasure into a
			// failed request.
			log.warn("[social] Apple grants of a deleted account not cleared: {}", ex.getClass().getSimpleName());
		}
	}
}
