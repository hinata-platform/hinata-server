package com.ahmadre.hinata.crypto;

import com.ahmadre.openfle.core.key.KeyEncryptor;
import com.ahmadre.openfle.core.key.LocalKeyEncryptor;
import org.junit.jupiter.api.Test;

import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HinataMasterKeyTest {

	/** Bytes 0..31. */
	static final String SECRET_32 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
	/** Bytes 1..48. */
	static final String SECRET_48 = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8w";

	@Test
	void derive_matchesTheVectors() {
		// SHA-256("hinata openfle master v1" || 0x00 || secret), computed outside Java.
		assertThat(HexFormat.of().formatHex(HinataMasterKey.derive(SECRET_32)))
				.isEqualTo("dba6800dd4b2e5394cd128b09a889a1fec45338ab001bbfd5514c762e1c69e3d");
		assertThat(HexFormat.of().formatHex(HinataMasterKey.derive(SECRET_48)))
				.isEqualTo("da5a5e72395b63f4ce88a8dc5edd49bef38a03bf4a42b589e1494765921c63d5");
	}

	@Test
	void keyEncryptor_wrapsUnderTheDerivedKey() {
		KeyEncryptor encryptor = HinataMasterKey.keyEncryptor(SECRET_32);
		byte[] aad = {1, 2, 3};
		byte[] wrapped = encryptor.wrap(new byte[32], aad);

		KeyEncryptor fromVector = new LocalKeyEncryptor(Map.of(HinataMasterKey.ID,
				HexFormat.of().parseHex("dba6800dd4b2e5394cd128b09a889a1fec45338ab001bbfd5514c762e1c69e3d")), HinataMasterKey.ID);
		assertThat(encryptor.activeId()).isEqualTo("hinata-data-v1");
		assertThat(fromVector.unwrap(HinataMasterKey.ID, wrapped, aad)).isEqualTo(new byte[32]);
	}

	@Test
	void withoutASecret_theServerDoesNotStart() {
		assertThatThrownBy(() -> HinataMasterKey.keyEncryptor(""))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_DATA_SECRET is not set")
				.hasMessageContaining("openssl rand -base64 32");
		assertThatThrownBy(() -> HinataMasterKey.keyEncryptor(null))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_DATA_SECRET is not set");
	}

	@Test
	void aShortSecret_isRefused() {
		String bytes31 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHg==";
		assertThatThrownBy(() -> HinataMasterKey.keyEncryptor(bytes31))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("31 bytes");
	}

	@Test
	void invalidBase64_isRefusedWithoutQuotingIt() {
		assertThatThrownBy(() -> HinataMasterKey.keyEncryptor("not*base64*at*all*xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("not valid Base64")
				.hasMessageNotContaining("not*base64");
	}
}
