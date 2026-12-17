package com.ahmadre.hinata.me;

import com.ahmadre.hinata.auth.SecurityPolicy;
import com.ahmadre.hinata.common.ApiException;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Failed confirmations per account ({@link AccountConfirmation}): of a link to Apple or Google, or
 * of an address change. Kept apart from failed sign-ins:
 * nothing a sign-in names can reach this counter, so nobody locks a person's linking from outside,
 * and a lock here locks no one out of signing in. The thresholds are the sign-in ones.
 */
@Component
class LinkAttempts {

	private final MongoTemplate mongo;
	private final SecurityPolicy policy;

	LinkAttempts(MongoTemplate mongo, SecurityPolicy policy) {
		this.mongo = mongo;
		this.policy = policy;
	}

	/** Refuses with 429 while [userId] is locked after too many wrong confirmations. */
	void assertNotBlocked(String userId) {
		LinkAttempt attempt = mongo.findById(userId, LinkAttempt.class);
		if (attempt != null && attempt.getBlockedUntil() != null && attempt.getBlockedUntil().isAfter(Instant.now())) {
			throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "error.auth.tooManyAttempts");
		}
	}

	/** Counts one wrong confirmation, atomically, and locks once the threshold is reached. */
	void failed(String userId) {
		Instant now = Instant.now();
		LinkAttempt attempt = mongo.findAndModify(Query.query(Criteria.where("_id").is(userId)),
				new Update().inc("failures", 1).set("updatedAt", now),
				FindAndModifyOptions.options().upsert(true).returnNew(true), LinkAttempt.class);
		if (attempt != null && attempt.getFailures() >= policy.maxLoginAttempts()) {
			mongo.updateFirst(Query.query(Criteria.where("_id").is(userId)),
					Update.update("blockedUntil", now.plus(Duration.ofMinutes(policy.lockoutMinutes())))
							.set("failures", 0),
					LinkAttempt.class);
		}
	}

	void succeeded(String userId) {
		mongo.remove(Query.query(Criteria.where("_id").is(userId)), LinkAttempt.class);
	}

	@Data
	@NoArgsConstructor
	@Document("social_link_attempts")
	static class LinkAttempt {
		@Id
		private String userId;
		private int failures;
		private Instant blockedUntil;
		/** Forgotten two days after the last wrong confirmation. */
		@Indexed(expireAfter = "2d")
		private Instant updatedAt;
	}
}
