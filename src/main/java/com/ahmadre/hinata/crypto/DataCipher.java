package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.config.HinataProperties;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.Arrays;
import java.util.Base64;

/**
 * Encrypts secrets the server keeps in the database ({@link EncryptedFields}).
 *
 * <p>The key comes from {@code HINATA_DATA_SECRET}, Base64 of at least 32 bytes, and
 * from nowhere else. It is SHA-256 over a label, a zero byte and the decoded secret,
 * so the same value pasted into another variable still gives a different key. A set
 * but unusable secret stops the start: running on would write plaintext beside values
 * nobody can read any more.
 *
 * <p>The stored form is {@code v1:} followed by Base64 of a fresh 96-bit nonce and the
 * AES-256-GCM ciphertext with its 128-bit tag. Authenticated along with it is
 * {@code v1:} and the field the value belongs to ({@code user.totpSecret}), so a value
 * copied into another field does not decrypt there.
 */
@Component
public class DataCipher {

	static final String VERSION = "v1:";
	private static final byte[] KEY_LABEL = "hinata data v1".getBytes(StandardCharsets.US_ASCII);
	private static final String TRANSFORM = "AES/GCM/NoPadding";
	private static final int NONCE_BYTES = 12;
	private static final int TAG_BITS = 128;

	/** The least key material accepted: 256 bits. */
	static final int MIN_SECRET_BYTES = 32;

	private final SecretKey key;
	private final SecureRandom random = new SecureRandom();

	@Autowired
	public DataCipher(HinataProperties properties) {
		this(properties.getDataSecret());
	}

	DataCipher(String secret) {
		this.key = keyFrom(secret);
	}

	/** Whether a key is set. Without one, values are written as they are. */
	public boolean isConfigured() {
		return key != null;
	}

	/** Whether [stored] is in the encrypted form. */
	public static boolean isEncrypted(String stored) {
		return stored != null && stored.startsWith(VERSION);
	}

	/**
	 * Encrypts [plain] for [field].
	 *
	 * @throws IllegalStateException when no key is configured; ask {@link #isConfigured()} first
	 */
	public String encrypt(String plain, String field) {
		SecretKey secretKey = requireKey();
		try {
			byte[] nonce = new byte[NONCE_BYTES];
			random.nextBytes(nonce);
			Cipher cipher = Cipher.getInstance(TRANSFORM);
			cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, nonce));
			cipher.updateAAD(associatedData(field));
			byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
			return VERSION + Base64.getEncoder().encodeToString(
					ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array());
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("data encryption failed", e);
		}
	}

	/**
	 * Decrypts a value written by {@link #encrypt} for the same [field].
	 *
	 * @throws IllegalArgumentException when the value was tampered with, written under
	 *         another key or for another field; the message quotes nothing
	 * @throws IllegalStateException when no key is configured
	 */
	public String decrypt(String stored, String field) {
		if (key == null) {
			throw new IllegalStateException("an encrypted value is stored in " + field
					+ ", but HINATA_DATA_SECRET is not configured");
		}
		if (!isEncrypted(stored)) {
			throw unreadable(field);
		}
		byte[] sealed;
		try {
			sealed = Base64.getDecoder().decode(stored.substring(VERSION.length()));
		}
		catch (IllegalArgumentException _) {
			throw unreadable(field);
		}
		if (sealed.length < NONCE_BYTES + TAG_BITS / 8) {
			throw unreadable(field);
		}
		try {
			Cipher cipher = Cipher.getInstance(TRANSFORM);
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed, 0, NONCE_BYTES));
			cipher.updateAAD(associatedData(field));
			return new String(cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES), StandardCharsets.UTF_8);
		}
		catch (AEADBadTagException _) {
			throw unreadable(field);
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("data decryption failed", e);
		}
	}

	private SecretKey requireKey() {
		if (key == null) {
			throw new IllegalStateException("HINATA_DATA_SECRET is not configured");
		}
		return key;
	}

	private static byte[] associatedData(String field) {
		return (VERSION + field).getBytes(StandardCharsets.UTF_8);
	}

	/** A fresh exception without a cause, so nothing of the stored value travels with it. */
	private static IllegalArgumentException unreadable(String field) {
		return new IllegalArgumentException("stored value of " + field + " cannot be decrypted with the configured key");
	}

	private static SecretKey keyFrom(String secret) {
		if (secret == null || secret.isBlank()) {
			return null;
		}
		byte[] material;
		try {
			material = Base64.getDecoder().decode(secret.replaceAll("\\s", ""));
		}
		catch (IllegalArgumentException _) {
			throw new IllegalStateException("HINATA_DATA_SECRET is not valid Base64 (create one with: openssl rand -base64 32)");
		}
		try {
			if (material.length < MIN_SECRET_BYTES) {
				throw new IllegalStateException("HINATA_DATA_SECRET holds " + material.length + " bytes but needs at least "
						+ MIN_SECRET_BYTES + " (create one with: openssl rand -base64 32)");
			}
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(KEY_LABEL);
			digest.update((byte) 0);
			return new SecretKeySpec(digest.digest(material), "AES");
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
		finally {
			Arrays.fill(material, (byte) 0);
		}
	}
}
