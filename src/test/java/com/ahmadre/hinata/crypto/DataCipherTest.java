package com.ahmadre.hinata.crypto;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The stored form of database secrets: bound to its field, refused under another key, no key no encryption. */
class DataCipherTest {

	static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="; // Base64 of 32 bytes
	private static final String OTHER_KEY = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes());

	@Test
	void encrypt_thenDecryptForTheSameField_returnsThePlaintext() {
		DataCipher cipher = new DataCipher(KEY);

		String stored = cipher.encrypt("JBSWY3DPEHPK3PXP", "user.totpSecret");

		assertThat(stored).startsWith("v1:").doesNotContain("JBSWY3DPEHPK3PXP");
		assertThat(DataCipher.isEncrypted(stored)).isTrue();
		assertThat(cipher.decrypt(stored, "user.totpSecret")).isEqualTo("JBSWY3DPEHPK3PXP");
		assertThat(cipher.encrypt("same", "f")).isNotEqualTo(cipher.encrypt("same", "f"));
	}

	@Test
	void decrypt_forAnotherField_fails() {
		DataCipher cipher = new DataCipher(KEY);
		String stored = cipher.encrypt("smtp-password", "settings.smtp.password");

		assertThatThrownBy(() -> cipher.decrypt(stored, "settings.ldap.managerPassword"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageNotContaining("smtp-password")
				.hasNoCause();
	}

	@Test
	void decrypt_withOneChangedByte_fails() {
		DataCipher cipher = new DataCipher(KEY);
		byte[] raw = Base64.getDecoder().decode(cipher.encrypt("secret", "f").substring(3));
		raw[raw.length - 1] ^= 0x01;
		String tampered = "v1:" + Base64.getEncoder().encodeToString(raw);

		assertThatThrownBy(() -> cipher.decrypt(tampered, "f")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void decrypt_underAnotherKey_fails() {
		String stored = new DataCipher(KEY).encrypt("secret", "f");

		assertThatThrownBy(() -> new DataCipher(OTHER_KEY).decrypt(stored, "f")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void withoutAKey_nothingIsEncrypted_andAnEncryptedValueIsRefused() {
		DataCipher none = new DataCipher("");
		String stored = new DataCipher(KEY).encrypt("secret", "user.totpSecret");

		assertThat(none.isConfigured()).isFalse();
		assertThatThrownBy(() -> none.encrypt("x", "f")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> none.decrypt(stored, "user.totpSecret"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_DATA_SECRET");
	}

	@Test
	void aSecretOf31Bytes_stopsTheStart() {
		String short31 = Base64.getEncoder().encodeToString(new byte[31]);

		assertThatThrownBy(() -> new DataCipher(short31))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("31 bytes");
		assertThat(new DataCipher(Base64.getEncoder().encodeToString(new byte[32])).isConfigured()).isTrue();
	}

	@Test
	void aSecretThatIsNotBase64_stopsTheStartWithoutQuotingIt() {
		assertThatThrownBy(() -> new DataCipher("not*base64*at*all"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageNotContaining("not*base64")
				.hasNoCause();
	}

	@Test
	void theConverter_encryptsOnlyWithAKey_andReadsPlaintextAsItIs() {
		EncryptedStringConverter with = new EncryptedStringConverter(new DataCipher(KEY), "user.totpSecret");
		EncryptedStringConverter without = new EncryptedStringConverter(new DataCipher(""), "user.totpSecret");

		Object written = with.write("JBSWY3DPEHPK3PXP", null);
		assertThat((String) written).startsWith("v1:");
		assertThat(with.read(written, null)).isEqualTo("JBSWY3DPEHPK3PXP");
		assertThat(with.read("old-plaintext", null)).isEqualTo("old-plaintext");
		assertThat(without.write("JBSWY3DPEHPK3PXP", null)).isEqualTo("JBSWY3DPEHPK3PXP");
		assertThatThrownBy(() -> without.read(written, null)).isInstanceOf(IllegalStateException.class);
	}
}
