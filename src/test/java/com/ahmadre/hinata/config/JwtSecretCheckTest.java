package com.ahmadre.hinata.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The server does not start without a real {@code HINATA_JWT_SECRET}. */
class JwtSecretCheckTest {

	private static final String GOOD = "a".repeat(64);

	@Test
	void withoutSecret_refusesToStart() {
		assertThatThrownBy(() -> check(new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_JWT_SECRET is not set");
		assertThatThrownBy(() -> check(new MockEnvironment().withProperty("hinata.jwt.secret", "  ")))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_JWT_SECRET is not set");
	}

	@Test
	void withTheOldExampleValue_refusesToStart() {
		String example = "change-me-change-me-change-me-change-me-change-me-change-me-1234";

		assertThatThrownBy(() -> check(new MockEnvironment().withProperty("hinata.jwt.secret", example)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("example");
	}

	@Test
	void withFewerThan64Bytes_refusesToStart_withoutQuotingIt() {
		String shortSecret = "s3cr3t-".repeat(9);

		assertThatThrownBy(() -> check(new MockEnvironment().withProperty("hinata.jwt.secret", shortSecret)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("63 bytes")
				.hasMessageNotContaining(shortSecret);
	}

	@Test
	void with64Bytes_starts() {
		assertThatCode(() -> check(new MockEnvironment().withProperty("hinata.jwt.secret", GOOD)))
				.doesNotThrowAnyException();
	}

	private static void check(MockEnvironment env) {
		new JwtSecretCheck().postProcessEnvironment(env, null);
	}
}
