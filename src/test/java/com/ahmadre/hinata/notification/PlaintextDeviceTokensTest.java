package com.ahmadre.hinata.notification;

import com.ahmadre.openfle.core.FieldContext;
import org.bson.types.Binary;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Plaintext is taken in the push token field only. */
class PlaintextDeviceTokensTest {

	private final PlaintextDeviceTokens reader = new PlaintextDeviceTokens();

	@Test
	void takesAPlaintextToken_inThePushTokenField() {
		FieldContext context = new FieldContext("deviceToken.token", "default", true);

		assertThat(reader.supports("fcm-plain", context)).isTrue();
		assertThat(reader.read("fcm-plain", context)).isEqualTo("fcm-plain");
	}

	@Test
	void takesNothingElse() {
		FieldContext token = new FieldContext("deviceToken.token", "default", true);

		assertThat(reader.supports("TOTPSECRETBASE32", new FieldContext("user.totpSecret", "default"))).isFalse();
		assertThat(reader.supports("", token)).isFalse();
		assertThat(reader.supports(" ", token)).isFalse();
		assertThat(reader.supports(new Binary((byte) 0x80, new byte[] {1, 2, 3}), token)).isFalse();
		assertThat(reader.supports(null, token)).isFalse();
	}
}
