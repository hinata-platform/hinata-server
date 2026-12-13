package com.ahmadre.hinata.git;

import org.springframework.stereotype.Component;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * Encrypts the Git secrets the server keeps at rest: provider access tokens, webhook
 * signing secrets and the token parked on an OAuth session.
 *
 * <p>The stored form is {@code v1:} followed by Base64 of a fresh 96-bit nonce and the
 * AES-256-GCM ciphertext with its 128-bit tag. The key is SHA-256 over a label, a zero
 * byte and the <em>effective</em> token secret ({@link GitIntegrationSettings}: an
 * admin's runtime override, else {@code HINATA_GIT_TOKEN_SECRET}). Authenticated along
 * with the ciphertext is {@code v1:} plus what the value is for ({@link #TOKEN},
 * {@link #WEBHOOK}, {@link #OAUTH_SESSION}), so a webhook secret cannot be passed off
 * as an access token.
 *
 * <p>Nothing is encrypted without a real secret of at least 32 characters
 * ({@link GitIntegrationSettings#tokenSecretConfigured()}); {@link #encrypt} throws
 * {@link GitSecretMissingException} instead. The placeholder from the public source
 * is only still used to <em>read</em> values written before this format existed
 * (Base64 of IV and ciphertext, no prefix), so {@link GitSecretMigration} can carry
 * them over.
 *
 * <p>The key is derived lazily and cached until the secret changes, so an admin
 * rotating the token secret takes effect without a restart. Rotating it makes every
 * stored value unreadable; affected projects reconnect.
 */
@Component
public class TokenCipher {

	/** A provider access token on a connected repository. */
	public static final String TOKEN = "token";
	/** The secret a provider signs webhook deliveries with. */
	public static final String WEBHOOK = "webhook";
	/** The provider token parked on an OAuth session until a repository is chosen. */
	public static final String OAUTH_SESSION = "oauth-session";

	private static final Set<String> PURPOSES = Set.of(TOKEN, WEBHOOK, OAUTH_SESSION);
	private static final String VERSION = "v1:";
	private static final byte[] KEY_LABEL = "hinata git secret v1".getBytes(StandardCharsets.US_ASCII);
	private static final String TRANSFORM = "AES/GCM/NoPadding";
	private static final int NONCE_BYTES = 12;
	private static final int TAG_BITS = 128;

	private final GitIntegrationSettings config;
	private final SecureRandom random = new SecureRandom();

	// Cache the derived key so we only re-hash when the secret actually changes.
	private volatile String cachedSecret;
	private volatile SecretKey cachedKey;

	public TokenCipher(GitIntegrationSettings config) {
		this.config = config;
	}

	/** Whether a value is in the current format. {@code null} and blank count as current: there is nothing to carry over. */
	public static boolean isCurrent(String stored) {
		return stored == null || stored.isBlank() || stored.startsWith(VERSION);
	}

	/**
	 * Encrypts [plaintext] for [purpose]; returns {@code null} for a {@code null}/blank input.
	 *
	 * @throws GitSecretMissingException when no real token secret is configured
	 */
	public String encrypt(String plaintext, String purpose) {
		requirePurpose(purpose);
		if (plaintext == null || plaintext.isBlank()) {
			return null;
		}
		SecretKey key = currentKey();
		try {
			byte[] nonce = new byte[NONCE_BYTES];
			random.nextBytes(nonce);
			Cipher cipher = Cipher.getInstance(TRANSFORM);
			cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
			cipher.updateAAD(associatedData(purpose));
			byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
			byte[] stored = ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array();
			return VERSION + Base64.getEncoder().encodeToString(stored);
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("Git secret encryption failed", e);
		}
	}

	/**
	 * Decrypts a value written by {@link #encrypt} for the same [purpose], or a value in
	 * the old format; {@code null}-safe.
	 *
	 * @throws IllegalArgumentException when the value was tampered with, written under
	 *         another secret or for another purpose, or is in no known format; the
	 *         message quotes nothing
	 * @throws GitSecretMissingException for a {@code v1:} value while no real token secret is configured
	 */
	public String decrypt(String stored, String purpose) {
		requirePurpose(purpose);
		if (stored == null || stored.isBlank()) {
			return null;
		}
		if (stored.startsWith(VERSION)) {
			return open(currentKey(), decode(stored.substring(VERSION.length())), associatedData(purpose));
		}
		byte[] legacy = decode(stored);
		String secret = config.tokenSecret();
		if (secret != null && !secret.isBlank() && !GitIntegrationSettings.DEFAULT_TOKEN_SECRET.equals(secret)) {
			try {
				return open(legacyKey(secret), legacy, null);
			}
			catch (IllegalArgumentException _) {
				// not under this secret: try the placeholder every unconfigured instance used
			}
		}
		return open(legacyKey(GitIntegrationSettings.DEFAULT_TOKEN_SECRET), legacy, null);
	}

	private SecretKey currentKey() {
		if (!config.tokenSecretConfigured()) {
			throw new GitSecretMissingException();
		}
		String secret = config.tokenSecret();
		SecretKey cached = cachedKey;
		if (cached != null && secret.equals(cachedSecret)) {
			return cached;
		}
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(KEY_LABEL);
			digest.update((byte) 0);
			SecretKey derived = new SecretKeySpec(digest.digest(secret.getBytes(StandardCharsets.UTF_8)), "AES");
			this.cachedKey = derived;
			this.cachedSecret = secret;
			return derived;
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	/** The key of the old format: plain SHA-256 of the secret, no label. Read-only. */
	private static SecretKey legacyKey(String secret) {
		try {
			return new SecretKeySpec(MessageDigest.getInstance("SHA-256")
					.digest(secret.getBytes(StandardCharsets.UTF_8)), "AES");
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	private static String open(SecretKey key, byte[] sealed, byte[] aad) {
		if (sealed.length < NONCE_BYTES + TAG_BITS / 8) {
			throw unreadable();
		}
		try {
			Cipher cipher = Cipher.getInstance(TRANSFORM);
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed, 0, NONCE_BYTES));
			if (aad != null) {
				cipher.updateAAD(aad);
			}
			return new String(cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES), StandardCharsets.UTF_8);
		}
		catch (AEADBadTagException _) {
			throw unreadable();
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("Git secret decryption failed", e);
		}
	}

	private static byte[] decode(String base64) {
		try {
			return Base64.getDecoder().decode(base64);
		}
		catch (IllegalArgumentException _) {
			throw unreadable();
		}
	}

	private static byte[] associatedData(String purpose) {
		return (VERSION + purpose).getBytes(StandardCharsets.US_ASCII);
	}

	private static void requirePurpose(String purpose) {
		if (!PURPOSES.contains(purpose)) {
			throw new IllegalArgumentException("unknown purpose for a Git secret");
		}
	}

	/** A fresh exception without a cause, so nothing of the stored value travels with it. */
	private static IllegalArgumentException unreadable() {
		return new IllegalArgumentException("stored Git secret cannot be decrypted with the configured key");
	}
}
