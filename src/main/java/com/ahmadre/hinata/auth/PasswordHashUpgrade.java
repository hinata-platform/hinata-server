package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

/**
 * Re-hashes a password in the current format once its owner has proven it at sign-in, so
 * BCrypt hashes turn into Argon2id ones as people log in.
 *
 * <p>The new hash only replaces the exact hash that was checked. When the password changed in
 * the meantime (a reset, another session), the newer value stays and nothing is written.
 */
@Component
@RequiredArgsConstructor
public class PasswordHashUpgrade {

	private final MongoTemplate mongo;
	private final PasswordEncoder passwordEncoder;

	/**
	 * Stores a fresh hash of {@code rawPassword} for {@code user} if the stored hash uses an
	 * older format. The caller must have verified {@code rawPassword} against that hash.
	 *
	 * @return whether a new hash was written
	 */
	public boolean upgrade(User user, String rawPassword) {
		String checked = user.getPasswordHash();
		if (checked == null || rawPassword == null || !passwordEncoder.upgradeEncoding(checked)) {
			return false;
		}
		String fresh = passwordEncoder.encode(rawPassword);
		long modified = mongo.updateFirst(
				query(where("_id").is(user.getId()).and("passwordHash").is(checked)),
				new Update().set("passwordHash", fresh), User.class).getModifiedCount();
		if (modified != 1) {
			return false;
		}
		user.setPasswordHash(fresh);
		return true;
	}
}
