package com.ahmadre.hinata.git;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The stored form of Git secrets: authenticated per purpose, refused without a real secret, old values still readable. */
class TokenCipherTest {

	private static final String SECRET = "a-real-token-secret-of-forty-characters!";
	private static final String OTHER_SECRET = "another-token-secret-of-forty-characters";

	@ParameterizedTest
	@ValueSource(strings = {TokenCipher.TOKEN, TokenCipher.WEBHOOK, TokenCipher.OAUTH_SESSION})
	void encrypt_thenDecryptForTheSamePurpose_returnsThePlaintext(String purpose) {
		TokenCipher cipher = cipher(SECRET);

		String stored = cipher.encrypt("ghp_plaintext", purpose);

		assertThat(stored).startsWith("v1:").doesNotContain("ghp_plaintext");
		assertThat(TokenCipher.isCurrent(stored)).isTrue();
		assertThat(cipher.decrypt(stored, purpose)).isEqualTo("ghp_plaintext");
	}

	@Test
	void encrypt_twice_usesAFreshNonceEachTime() {
		TokenCipher cipher = cipher(SECRET);

		assertThat(cipher.encrypt("same", TokenCipher.TOKEN)).isNotEqualTo(cipher.encrypt("same", TokenCipher.TOKEN));
	}

	@Test
	void decrypt_forAnotherPurpose_fails() {
		TokenCipher cipher = cipher(SECRET);
		String webhookSecret = cipher.encrypt("whsec", TokenCipher.WEBHOOK);

		assertThatThrownBy(() -> cipher.decrypt(webhookSecret, TokenCipher.TOKEN))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageNotContaining("whsec")
				.hasNoCause();
	}

	@Test
	void decrypt_withOneChangedByte_fails() {
		TokenCipher cipher = cipher(SECRET);
		String stored = cipher.encrypt("ghp_plaintext", TokenCipher.TOKEN);
		byte[] raw = Base64.getDecoder().decode(stored.substring(3));
		raw[raw.length / 2] ^= 0x01;
		String tampered = "v1:" + Base64.getEncoder().encodeToString(raw);

		assertThatThrownBy(() -> cipher.decrypt(tampered, TokenCipher.TOKEN)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void decrypt_underAnotherSecret_fails() {
		String stored = cipher(SECRET).encrypt("ghp_plaintext", TokenCipher.TOKEN);

		assertThatThrownBy(() -> cipher(OTHER_SECRET).decrypt(stored, TokenCipher.TOKEN))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void decrypt_ofSomethingThatIsNoValue_failsWithoutQuotingIt() {
		TokenCipher cipher = cipher(SECRET);

		assertThatThrownBy(() -> cipher.decrypt("v1:not*base64", TokenCipher.TOKEN))
				.isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("not*base64");
		assertThatThrownBy(() -> cipher.decrypt("v1:AAAA", TokenCipher.TOKEN))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void aSecretOf31Characters_doesNotCountAsConfigured() {
		assertThat(settings("x".repeat(31)).tokenSecretConfigured()).isFalse();
		assertThat(settings("x".repeat(32)).tokenSecretConfigured()).isTrue();
		assertThat(settings(GitIntegrationSettings.DEFAULT_TOKEN_SECRET).tokenSecretConfigured()).isFalse();
		assertThat(settings("").tokenSecretConfigured()).isFalse();
	}

	@Test
	void theAdminOverride_winsOverTheEnvironment() {
		ServerSettings server = new ServerSettings();
		server.getGitIntegration().setTokenSecret(OTHER_SECRET);
		String stored = cipher(settings(SECRET, server)).encrypt("ghp_plaintext", TokenCipher.TOKEN);

		assertThat(cipher(OTHER_SECRET).decrypt(stored, TokenCipher.TOKEN)).isEqualTo("ghp_plaintext");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "short-secret-31-characters-long", GitIntegrationSettings.DEFAULT_TOKEN_SECRET})
	void encrypt_withoutARealSecret_throws(String secret) {
		TokenCipher cipher = cipher(secret);

		assertThatThrownBy(() -> cipher.encrypt("ghp_plaintext", TokenCipher.TOKEN))
				.isInstanceOf(GitSecretMissingException.class);
	}

	@Test
	void decrypt_ofACurrentValueWithoutASecret_throws() {
		String stored = cipher(SECRET).encrypt("ghp_plaintext", TokenCipher.TOKEN);

		assertThatThrownBy(() -> cipher("").decrypt(stored, TokenCipher.TOKEN))
				.isInstanceOf(GitSecretMissingException.class);
	}

	@Test
	void anOldValueUnderThePlaceholder_isRead() throws Exception {
		String old = legacyEncrypt("ghp_old", GitIntegrationSettings.DEFAULT_TOKEN_SECRET);

		assertThat(TokenCipher.isCurrent(old)).isFalse();
		assertThat(cipher(SECRET).decrypt(old, TokenCipher.TOKEN)).isEqualTo("ghp_old");
		assertThat(cipher("").decrypt(old, TokenCipher.WEBHOOK)).isEqualTo("ghp_old");
	}

	@Test
	void anOldValueUnderTheConfiguredSecret_isRead() throws Exception {
		String old = legacyEncrypt("ghp_old", SECRET);

		assertThat(cipher(SECRET).decrypt(old, TokenCipher.TOKEN)).isEqualTo("ghp_old");
		assertThatThrownBy(() -> cipher(OTHER_SECRET).decrypt(old, TokenCipher.TOKEN))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void nullAndBlank_passThrough() {
		TokenCipher cipher = cipher(SECRET);

		assertThat(cipher.encrypt(null, TokenCipher.TOKEN)).isNull();
		assertThat(cipher.encrypt(" ", TokenCipher.TOKEN)).isNull();
		assertThat(cipher.decrypt(null, TokenCipher.TOKEN)).isNull();
		assertThat(TokenCipher.isCurrent(null)).isTrue();
	}

	@Test
	void anUnknownPurpose_isRefused() {
		assertThatThrownBy(() -> cipher(SECRET).encrypt("x", "password")).isInstanceOf(IllegalArgumentException.class);
	}

	/** The format before {@code v1:}: Base64(iv ‖ ciphertext ‖ tag), key SHA-256 of the bare secret, no associated data. */
	static String legacyEncrypt(String plaintext, String secret) throws Exception {
		byte[] iv = new byte[12];
		new SecureRandom().nextBytes(iv);
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.ENCRYPT_MODE,
				new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)), "AES"),
				new GCMParameterSpec(128, iv));
		byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
		return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
	}

	private static TokenCipher cipher(String envSecret) {
		return cipher(settings(envSecret));
	}

	private static TokenCipher cipher(GitIntegrationSettings settings) {
		return new TokenCipher(settings);
	}

	private static GitIntegrationSettings settings(String envSecret) {
		return settings(envSecret, new ServerSettings());
	}

	private static GitIntegrationSettings settings(String envSecret, ServerSettings server) {
		SettingsService service = mock(SettingsService.class);
		when(service.get()).thenReturn(server);
		HinataProperties properties = new HinataProperties();
		properties.getGitIntegration().setTokenSecret(envSecret);
		return new GitIntegrationSettings(service, properties);
	}
}
