package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.auth.sso.SsoHandoffService;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/** Issues and redeems {@link SocialLinkCode}s: once, within two minutes, with the right verifier. */
@Service
public class SocialLinkCodes {

	private static final SecureRandom RANDOM = new SecureRandom();
	private static final long LIFETIME_SECONDS = 120;

	private final MongoTemplate mongo;

	public SocialLinkCodes(MongoTemplate mongo) {
		this.mongo = mongo;
	}

	/** Keeps [profile] behind a fresh code bound to [challenge] and returns the code. */
	public String issue(SocialProfile profile, String challenge) {
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		String code = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		mongo.insert(SocialLinkCode.builder().code(code).challenge(challenge)
				.provider(profile.provider()).issuer(profile.issuer()).subject(profile.subject())
				.email(profile.email()).emailVerified(profile.emailVerified()).privateRelay(profile.privateRelay())
				.name(profile.name()).hostedDomain(profile.hostedDomain())
				.appleRefreshToken(profile.appleRefreshToken()).appleClientId(profile.appleClientId())
				.createdAt(Instant.now()).build());
		return code;
	}

	/** The profile behind [code], once, for the app holding the verifier of its challenge. */
	public Optional<SocialProfile> redeem(String code, String verifier) {
		if (code == null || code.isBlank() || !SsoHandoffService.isVerifier(verifier)) {
			return Optional.empty();
		}
		SocialLinkCode found = mongo.findAndRemove(Query.query(Criteria.where("_id").is(code)
				.and("challenge").is(SsoHandoffService.challengeOf(verifier))), SocialLinkCode.class);
		if (found == null || found.getCreatedAt() == null
				|| found.getCreatedAt().plusSeconds(LIFETIME_SECONDS).isBefore(Instant.now())) {
			return Optional.empty();
		}
		return Optional.of(found.profile());
	}
}
