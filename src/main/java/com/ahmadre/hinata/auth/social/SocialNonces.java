package com.ahmadre.hinata.auth.social;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

/**
 * The nonces of the native path (SPEC 6.7 point 1). The app asks for one before it opens Apple's or
 * Google's sheet, and this server accepts it once and for that provider only. The ID token carries
 * it bound to this server's origin ({@link SocialVerification#bound}): the audience is the same for
 * every server, so a token another server had the app sign, even for a nonce relayed from here,
 * is worthless here.
 */
@Service
public class SocialNonces {

	/** How long the app has from asking for a nonce to handing in the token. */
	static final long LIFETIME_SECONDS = 300;
	private static final SecureRandom RANDOM = new SecureRandom();

	/** One nonce, by its value. */
	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	@Document("social_nonces")
	public static class SocialNonce {
		@Id
		private String nonce;
		private String provider;
		@Indexed(expireAfter = "600s")
		private Instant createdAt;
	}

	private final MongoTemplate mongo;

	public SocialNonces(MongoTemplate mongo) {
		this.mongo = mongo;
	}

	/** A fresh nonce for [provider]. */
	public String issue(String provider) {
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		mongo.insert(new SocialNonce(nonce, provider, Instant.now()));
		return nonce;
	}

	/** Whether [nonce] was issued for [provider], not yet used and not too old; uses it up either way. */
	public boolean use(String nonce, String provider) {
		if (nonce == null || nonce.isBlank() || nonce.length() > 128) {
			return false;
		}
		SocialNonce found = mongo.findAndRemove(Query.query(Criteria.where("_id").is(nonce)
				.and("provider").is(provider)), SocialNonce.class);
		return found != null && found.getCreatedAt() != null
				&& !found.getCreatedAt().plusSeconds(LIFETIME_SECONDS).isBefore(Instant.now());
	}
}
