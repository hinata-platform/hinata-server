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
 * Wrong answers per account where something the account already has is checked again: the
 * confirmation of a link to Apple or Google or of an address change ({@link AccountConfirmation}),
 * the current password when it is changed, a code to turn two-factor off or to renew its recovery
 * codes, and the code that completes a sign-in. One counter for all of them, so guessing at one
 * door does not reset another. Kept apart from failed sign-ins by name: nothing a sign-in form
 * names reaches this counter, so nobody locks a person out from outside. The thresholds are the
 * sign-in ones.
 *
 * <p>A try is counted before it is checked ({@link #begin}), so parallel requests cannot try more
 * than the threshold allows; {@link #succeeded} clears the count, {@link #failed} locks once it is
 * reached.
 */
@Component
public class ConfirmationAttempts {

	private final MongoTemplate mongo;
	private final SecurityPolicy policy;

	ConfirmationAttempts(MongoTemplate mongo, SecurityPolicy policy) {
		this.mongo = mongo;
		this.policy = policy;
	}

	/** Refuses with 429 while [userId] is locked, without counting. */
	public void assertNotBlocked(String userId) {
		LinkAttempt attempt = mongo.findById(userId, LinkAttempt.class);
		if (attempt != null && blocked(attempt, Instant.now())) {
			throw tooMany();
		}
	}

	/**
	 * Counts one try, atomically, before it is checked; refuses with 429 while [userId] is locked or
	 * once the tries in flight pass the threshold.
	 */
	public void begin(String userId) {
		Instant now = Instant.now();
		LinkAttempt attempt = mongo.findAndModify(Query.query(Criteria.where("_id").is(userId)),
				new Update().inc("failures", 1).set("updatedAt", now),
				FindAndModifyOptions.options().upsert(true).returnNew(true), LinkAttempt.class);
		if (attempt == null) {
			return;
		}
		if (blocked(attempt, now)) {
			throw tooMany();
		}
		if (attempt.getFailures() > policy.maxLoginAttempts()) {
			lock(userId, now);
			throw tooMany();
		}
	}

	/** The try counted by {@link #begin} was wrong: locks once the threshold is reached. */
	public void failed(String userId) {
		LinkAttempt attempt = mongo.findById(userId, LinkAttempt.class);
		if (attempt != null && attempt.getFailures() >= policy.maxLoginAttempts()) {
			lock(userId, Instant.now());
		}
	}

	public void succeeded(String userId) {
		mongo.remove(Query.query(Criteria.where("_id").is(userId)), LinkAttempt.class);
	}

	private void lock(String userId, Instant now) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(userId)),
				Update.update("blockedUntil", now.plus(Duration.ofMinutes(policy.lockoutMinutes()))).set("failures", 0),
				LinkAttempt.class);
	}

	private static boolean blocked(LinkAttempt attempt, Instant now) {
		return attempt.getBlockedUntil() != null && attempt.getBlockedUntil().isAfter(now);
	}

	private static ApiException tooMany() {
		return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "error.auth.tooManyAttempts");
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
