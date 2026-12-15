package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * The grants accounts hold at Apple (SPEC 6.6): kept when an account signs in with Apple or links
 * it, and revoked at Apple through Connect when the account lets go of Apple or is deleted. A
 * revoke that fails is recorded and the grant dropped all the same: the account goes either way,
 * and the person can still remove Hinata under "Sign in with Apple" in their Apple account.
 */
@Service
public class AppleTokens {

	private static final Logger log = LoggerFactory.getLogger(AppleTokens.class);

	private final AppleTokenRepository tokens;
	private final SocialGateway socialGateway;
	private final AuditService audit;

	public AppleTokens(AppleTokenRepository tokens, SocialGateway socialGateway, AuditService audit) {
		this.tokens = tokens;
		this.socialGateway = socialGateway;
		this.audit = audit;
	}

	/** Keeps [profile]'s grant for [userId], if Apple gave one; a newer grant replaces the older. */
	public void keep(String userId, SocialProfile profile) {
		if (SocialAvailability.APPLE.equals(profile.provider())) {
			store(userId, profile.appleClientId(), profile.appleRefreshToken());
		}
	}

	/** Keeps [sealed] as [userId]'s grant for Apple client [clientId], replacing an older one. */
	public void store(String userId, String clientId, String sealed) {
		if (userId == null || isBlank(clientId) || isBlank(sealed)) {
			return;
		}
		AppleToken token = tokens.findByUserIdAndClientId(userId, clientId)
				.orElseGet(() -> new AppleToken(userId, clientId, null, null));
		token.setSealed(sealed);
		token.setCreatedAt(Instant.now());
		try {
			tokens.save(token);
		} catch (DuplicateKeyException storedMeanwhile) {
			// The same grant arrived twice at once; the other one is kept.
		}
	}

	/** Revokes every grant [userId] holds at Apple and drops them, whether Apple answered or not. */
	public void revokeAll(String userId) {
		for (AppleToken token : tokens.findByUserId(userId)) {
			try {
				socialGateway.revoke(token.getSealed());
			} catch (SocialGatewayException ex) {
				log.warn("Apple grant not revoked: {}", ex.code());
				audit.event(AuditAction.SOCIAL_REVOKE_FAILED)
						.target(userId, null)
						.meta("provider", SocialAvailability.APPLE)
						.meta("reason", ex.code())
						.log();
			}
		}
		tokens.deleteByUserId(userId);
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}
}
