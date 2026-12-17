package com.ahmadre.hinata.me;

import com.ahmadre.hinata.auth.SecurityPolicy;
import com.ahmadre.hinata.common.ApiException;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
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
import java.util.function.BooleanSupplier;

/**
 * Wrong answers per account where something the account already has is checked again. Each
 * {@link Scope} counts on its own, so guessing behind one door locks only that door: a holder of
 * the mailbox who guesses reset codes does not lock the owner's sign-in, and a session that
 * guesses the password does not lock the sign-in either. Kept apart from failed sign-ins by name:
 * nothing a sign-in form names reaches these counters. The thresholds are the sign-in ones.
 *
 * <p>A try is counted before it is checked, so parallel requests cannot try more than the
 * threshold allows. While a scope is locked nothing is counted, so the lock ends when its time is
 * up and the next try starts from zero.
 */
@Component
public class ConfirmationAttempts {

	/** Which door a try was made at; each has its own counter and its own lock. */
	public enum Scope {
		/**
		 * The password, asked again from a session: to link Apple or Google, to change the address
		 * or the password itself. Keyed by the bare id, as before.
		 */
		ACCOUNT(""),
		/**
		 * A code from the authenticator or a recovery code, asked from a session: to link or change
		 * the address without a password, to turn two-factor off or to renew its recovery codes.
		 * Apart from the password, so a right password cannot clear wrong codes.
		 */
		ACCOUNT_CODE("code:"),
		/** The code that completes a sign-in after the password. */
		SIGN_IN("signin:"),
		/** The code a password reset asks for when the account has two-factor on. */
		RESET("reset:");

		private final String prefix;

		Scope(String prefix) {
			this.prefix = prefix;
		}

		String key(String userId) {
			return prefix + userId;
		}
	}

	private final MongoTemplate mongo;
	private final SecurityPolicy policy;

	ConfirmationAttempts(MongoTemplate mongo, SecurityPolicy policy) {
		this.mongo = mongo;
		this.policy = policy;
	}

	/** Refuses with 429 while [scope] of [userId] is locked, without counting. */
	public void assertNotBlocked(Scope scope, String userId) {
		LinkAttempt attempt = mongo.findById(scope.key(userId), LinkAttempt.class);
		if (attempt != null && blocked(attempt, Instant.now())) {
			throw tooMany();
		}
	}

	/**
	 * Counts one try, runs [check] and books its answer: a right one clears the count, a wrong one
	 * locks once the threshold is reached, and a check that throws gives the try back. Refuses
	 * with 429, without running [check], while the scope is locked or once the tries in flight
	 * pass the threshold.
	 */
	public boolean check(Scope scope, String userId, BooleanSupplier check) {
		String key = scope.key(userId);
		begin(key);
		boolean ok;
		try {
			ok = check.getAsBoolean();
		}
		catch (RuntimeException ex) {
			release(key);
			throw ex;
		}
		if (ok) {
			mongo.remove(Query.query(Criteria.where("_id").is(key)), LinkAttempt.class);
		}
		else {
			failed(key);
		}
		return ok;
	}

	private void begin(String key) {
		Instant now = Instant.now();
		// A lock whose time is up starts over from zero.
		mongo.updateFirst(Query.query(Criteria.where("_id").is(key).and("blockedUntil").lte(now)),
				new Update().set("failures", 0).unset("blockedUntil"), LinkAttempt.class);
		LinkAttempt attempt;
		try {
			attempt = count(key, now);
		}
		catch (DuplicateKeyException exists) {
			// Either the door is locked, or a parallel first try created the counter just now.
			LinkAttempt current = mongo.findById(key, LinkAttempt.class);
			if (current == null || blocked(current, now)) {
				throw tooMany();
			}
			try {
				attempt = count(key, now);
			}
			catch (DuplicateKeyException locked) {
				throw tooMany();
			}
		}
		if (attempt != null && attempt.getFailures() > policy.maxLoginAttempts()) {
			lock(key, now);
			throw tooMany();
		}
	}

	/** Counts only while not locked: a try at a locked door must not extend the lock. */
	private LinkAttempt count(String key, Instant now) {
		return mongo.findAndModify(
				Query.query(Criteria.where("_id").is(key).and("blockedUntil").not().gt(now)),
				new Update().inc("failures", 1).set("updatedAt", now),
				FindAndModifyOptions.options().upsert(true).returnNew(true), LinkAttempt.class);
	}

	private void failed(String key) {
		LinkAttempt attempt = mongo.findById(key, LinkAttempt.class);
		if (attempt != null && !blocked(attempt, Instant.now())
				&& attempt.getFailures() >= policy.maxLoginAttempts()) {
			lock(key, Instant.now());
		}
	}

	private void release(String key) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(key).and("failures").gt(0)),
				new Update().inc("failures", -1), LinkAttempt.class);
	}

	private void lock(String key, Instant now) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(key)),
				Update.update("blockedUntil", now.plus(Duration.ofMinutes(policy.lockoutMinutes())))
						.set("failures", 0).set("updatedAt", now),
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
		/** The account's id, prefixed by its {@link Scope}. */
		@Id
		private String userId;
		private int failures;
		private Instant blockedUntil;
		/** Forgotten two days after the last wrong confirmation. */
		@Indexed(expireAfter = "2d")
		private Instant updatedAt;
	}
}
