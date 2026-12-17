package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.auth.sso.SsoHandoffService;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * Issues and takes back {@link SocialLinkPledge}s: once, within ten minutes (HP-71). Taking one back
 * removes it whatever comes of it, so a code is spent by the first sign-in that carries it, even one
 * into another account.
 */
@Service
public class SocialLinkPledges {

	static final Duration LIFETIME = Duration.ofMinutes(10);
	private static final int MAX_CODE_LENGTH = 128;
	private static final SecureRandom RANDOM = new SecureRandom();

	private final MongoTemplate mongo;
	private final AppleTokens appleTokens;

	public SocialLinkPledges(MongoTemplate mongo, AppleTokens appleTokens) {
		this.mongo = mongo;
		this.appleTokens = appleTokens;
	}

	/**
	 * A pledge to link [profile] to [accountId], bound to [challenge], the S256 challenge of the app
	 * that started the sign-in; returns the code, which is stored only as its hash.
	 */
	public String issue(String accountId, SocialProfile profile, String challenge) {
		if (!SsoHandoffService.isChallenge(challenge)) {
			throw new IllegalArgumentException("A pledge needs the starting app's challenge");
		}
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		String code = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		mongo.insert(SocialLinkPledge.builder().hash(hash(code)).accountId(accountId).challenge(challenge)
				.provider(profile.provider()).issuer(profile.issuer()).subject(profile.subject())
				.appleRefreshToken(profile.appleRefreshToken()).appleClientId(profile.appleClientId())
				.createdAt(Instant.now()).build());
		return code;
	}

	/**
	 * Takes back the pledge behind [code] for the app holding [verifier], the verifier behind the
	 * challenge the pledge is bound to: removed then in any case, returned only while it counts and
	 * only for [accountId]. A pledge that does not come back lets go of Apple's grant. Asked for
	 * with another verifier, the pledge stays where it is and nothing comes back.
	 */
	public Optional<SocialLinkPledge> take(String code, String verifier, String accountId) {
		if (code == null || code.isBlank() || code.length() > MAX_CODE_LENGTH || accountId == null
				|| !SsoHandoffService.isVerifier(verifier)) {
			return Optional.empty();
		}
		SocialLinkPledge found = mongo.findAndRemove(Query.query(Criteria.where("_id").is(hash(code))
				.and("challenge").is(SsoHandoffService.challengeOf(verifier))), SocialLinkPledge.class);
		if (found == null) {
			return Optional.empty();
		}
		if (!counts(found, Instant.now()) || !accountId.equals(found.getAccountId())) {
			appleTokens.discard(found.profile());
			return Optional.empty();
		}
		return Optional.of(found);
	}

	/** Lets go of the pledges that ran out unused, and of Apple's grants in them. */
	@Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT1M")
	public void sweep() {
		Query expired = Query.query(Criteria.where("createdAt").lt(Instant.now().minus(LIFETIME)));
		SocialLinkPledge found;
		while ((found = mongo.findAndRemove(expired, SocialLinkPledge.class)) != null) {
			appleTokens.discard(found.profile());
		}
	}

	private static boolean counts(SocialLinkPledge pledge, Instant now) {
		return pledge.getCreatedAt() != null && pledge.getCreatedAt().plus(LIFETIME).isAfter(now);
	}

	static String hash(String code) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}
}
