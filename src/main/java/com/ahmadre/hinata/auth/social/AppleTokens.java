package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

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

	/** A grant this server holds at Apple for an account, without the sealed token itself. */
	public record Held(String clientId, Instant createdAt) {
	}

	/** The grants [userId] holds at Apple, for the person's own data report (Art. 15 GDPR). */
	public List<Held> held(String userId) {
		return tokens.findByUserId(userId).stream().map(token -> new Held(token.getClientId(), token.getCreatedAt()))
				.toList();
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
		try {
			save(userId, clientId, sealed);
		} catch (DuplicateKeyException storedMeanwhile) {
			// Another sign-in stored a grant for this client between the lookup and the save: this
			// one is the newer, so it replaces that one.
			save(userId, clientId, sealed);
		}
	}

	private void save(String userId, String clientId, String sealed) {
		AppleToken token = tokens.findByUserIdAndClientId(userId, clientId)
				.orElseGet(() -> new AppleToken(userId, clientId, null, null));
		token.setSealed(sealed);
		token.setCreatedAt(Instant.now());
		tokens.save(token);
	}

	/**
	 * Lets go of the grant in [profile] that no account here will keep: a sign-in refused before
	 * any account held its subject. Best effort, off the request; nothing is recorded against an
	 * account, as there is none.
	 */
	@Async
	public void discard(SocialProfile profile) {
		if (!SocialAvailability.APPLE.equals(profile.provider()) || isBlank(profile.appleRefreshToken())) {
			return;
		}
		try {
			socialGateway.revoke(profile.appleRefreshToken());
		} catch (SocialGatewayException ex) {
			log.info("Unkept Apple grant not revoked: {}", ex.code());
		} catch (RuntimeException ex) {
			log.info("Unkept Apple grant not revoked: {}", ex.getClass().getSimpleName());
		}
	}

	/** Revokes every grant [userId] holds at Apple and drops them, whether Apple answered or not. */
	public void revokeAll(String userId) {
		try {
			for (AppleToken token : tokens.findByUserId(userId)) {
				revoke(userId, token);
			}
		} finally {
			// Dropped here whatever Apple said: a grant this server no longer holds cannot leak.
			tokens.deleteByUserId(userId);
		}
	}

	private void revoke(String userId, AppleToken token) {
		String reason;
		try {
			socialGateway.revoke(token.getSealed());
			return;
		} catch (SocialGatewayException ex) {
			reason = ex.code();
		} catch (RuntimeException ex) {
			reason = "error";
		}
		log.warn("Apple grant not revoked: {}", reason);
		audit.event(AuditAction.SOCIAL_REVOKE_FAILED)
				.target(userId, null)
				.meta("provider", SocialAvailability.APPLE)
				.meta("reason", reason)
				.log();
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}
}
