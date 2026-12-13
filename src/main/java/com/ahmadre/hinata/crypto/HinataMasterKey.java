package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.openfle.core.key.KeyEncryptor;
import com.ahmadre.openfle.core.key.LocalKeyEncryptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/**
 * The OpenFLE master key, made from {@code HINATA_DATA_SECRET}.
 *
 * <p>The secret is Base64 of at least 32 bytes. OpenFLE takes exactly 32, so the key is
 * SHA-256 over a label, a zero byte and the decoded secret. The label differs from the
 * one the old {@code v1:} values were written with, so the two keys never coincide.
 *
 * <p>Without the secret the server does not start: the fields OpenFLE protects (2FA
 * secrets, passwords, tokens) would otherwise have nowhere safe to go.
 */
@Configuration(proxyBeanMethods = false)
public class HinataMasterKey {

	/** The id stored with every data key this master key wraps. */
	public static final String ID = "hinata-data-v1";

	private static final byte[] LABEL = "hinata openfle master v1".getBytes(StandardCharsets.US_ASCII);
	private static final int MIN_SECRET_BYTES = 32;
	private static final String HOW_TO = " (create one with: openssl rand -base64 32)";

	@Bean
	KeyEncryptor hinataKeyEncryptor(HinataProperties properties) {
		return keyEncryptor(properties.getDataSecret());
	}

	static KeyEncryptor keyEncryptor(String secret) {
		byte[] key = derive(secret);
		try {
			return new LocalKeyEncryptor(Map.of(ID, key), ID);
		}
		finally {
			Arrays.fill(key, (byte) 0);
		}
	}

	static byte[] derive(String secret) {
		if (secret == null || secret.isBlank()) {
			throw new IllegalStateException("HINATA_DATA_SECRET is not set" + HOW_TO);
		}
		byte[] material;
		try {
			material = Base64.getDecoder().decode(secret.replaceAll("\\s", ""));
		}
		catch (IllegalArgumentException _) {
			// The decoder's message would quote a character of the secret.
			throw new IllegalStateException("HINATA_DATA_SECRET is not valid Base64" + HOW_TO);
		}
		try {
			if (material.length < MIN_SECRET_BYTES) {
				throw new IllegalStateException("HINATA_DATA_SECRET holds " + material.length
						+ " bytes but needs at least " + MIN_SECRET_BYTES + HOW_TO);
			}
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(LABEL);
			digest.update((byte) 0);
			return digest.digest(material);
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
		finally {
			Arrays.fill(material, (byte) 0);
		}
	}
}
