package com.ahmadre.hinata.me;

import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Stores and consumes 2FA recovery codes. Codes are only ever held as hashes
 * (Argon2id, older ones BCrypt);
 * the plaintext set is shown to the user exactly once at generation.
 */
@Service
@RequiredArgsConstructor
public class RecoveryCodeService {

	private final PasswordEncoder passwordEncoder;
	private final MongoTemplate mongo;

	/** Hashes a freshly generated set for storage on the user document. */
	public List<String> hashAll(List<String> plainCodes) {
		List<String> hashes = new ArrayList<>(plainCodes.size());
		for (String code : plainCodes) {
			hashes.add(passwordEncoder.encode(normalize(code)));
		}
		return hashes;
	}

	/**
	 * If {@code input} matches an unused recovery code, spends it and returns true. The code is
	 * pulled from the stored set in one step, so two requests cannot both spend it, and nothing
	 * else on the user document is written. Spaces, dashes and case do not matter.
	 */
	public boolean consume(User user, String input) {
		if (input == null || user.getRecoveryCodeHashes() == null) return false;
		String candidate = normalize(input);
		for (String hash : List.copyOf(user.getRecoveryCodeHashes())) {
			if (passwordEncoder.matches(candidate, hash)) {
				user.getRecoveryCodeHashes().remove(hash);
				return mongo.updateFirst(
						Query.query(Criteria.where("_id").is(user.getId()).and("recoveryCodeHashes").is(hash)),
						new Update().pull("recoveryCodeHashes", hash), User.class).getModifiedCount() == 1;
			}
		}
		return false;
	}

	/** Upper case without spaces; a ten-character code gets its dash back, as it was stored. */
	private String normalize(String code) {
		String plain = code.toUpperCase(Locale.ROOT).replaceAll("[\\s\\-\u2010-\u2015\u2212]", "");
		return plain.length() == 10 ? plain.substring(0, 5) + "-" + plain.substring(5) : plain;
	}
}
