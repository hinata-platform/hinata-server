package com.ahmadre.hinata.config;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * New hashes are Argon2id with the second recommended set of RFC 9106; the BCrypt hashes stored
 * before keep working and ask to be replaced.
 */
class PasswordHashingTest {

	private static final String PASSWORD = "Korrekt-Pferd-Batterie-2026";
	private final PasswordEncoder encoder = PasswordHashing.encoder();

	@Test
	void encode_yieldsArgon2idWithRfc9106SecondRecommendation() {
		String hash = encoder.encode(PASSWORD);

		assertThat(hash).startsWith("{argon2}$argon2id$v=19$m=65536,t=3,p=4$");
		assertThat(encoder.matches(PASSWORD, hash)).isTrue();
		assertThat(encoder.upgradeEncoding(hash)).isFalse();
	}

	@Test
	void encode_ofTheSamePasswordTwice_differs() {
		assertThat(encoder.encode(PASSWORD)).isNotEqualTo(encoder.encode(PASSWORD));
	}

	@Test
	void matches_aBcryptHashWithoutPrefix_asStoredUntilNow() {
		String legacy = new BCryptPasswordEncoder(4).encode(PASSWORD);
		assertThat(legacy).startsWith("$2a$");

		assertThat(encoder.matches(PASSWORD, legacy)).isTrue();
		assertThat(encoder.upgradeEncoding(legacy)).isTrue();
	}

	@Test
	void matches_aBcryptHashWithPrefix() {
		String prefixed = "{bcrypt}" + new BCryptPasswordEncoder(4).encode(PASSWORD);

		assertThat(encoder.matches(PASSWORD, prefixed)).isTrue();
		assertThat(encoder.upgradeEncoding(prefixed)).isTrue();
	}

	@Test
	void matches_withAWrongPassword_failsForBothFormats() {
		String legacy = new BCryptPasswordEncoder(4).encode(PASSWORD);
		String current = encoder.encode(PASSWORD);

		assertThat(encoder.matches("falsch", legacy)).isFalse();
		assertThat(encoder.matches("falsch", current)).isFalse();
	}

	@Test
	void matches_withoutAHashOrWithAnUnknownScheme_isFalse() {
		assertThat(encoder.matches(PASSWORD, null)).isFalse();
		assertThat(encoder.matches(PASSWORD, "")).isFalse();
		assertThat(encoder.matches(null, null)).isFalse();
		assertThat(encoder.matches(PASSWORD, "{noop}" + PASSWORD)).isFalse();
	}

	@Test
	void encode_tenHashes_reportsTheMeanTime() {
		encoder.matches(PASSWORD, encoder.encode(PASSWORD));
		long start = System.nanoTime();
		for (int i = 0; i < 10; i++) {
			encoder.encode(PASSWORD);
		}
		long meanMillis = (System.nanoTime() - start) / 10 / 1_000_000;
		System.out.println("Argon2id m=64 MiB, t=3, p=4: " + meanMillis + " ms per hash");
		assertThat(meanMillis).isLessThan(1000);
	}
}
