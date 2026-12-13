package com.ahmadre.hinata.config;

import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;

/**
 * How passwords and the other secrets people type or are handed (recovery codes, invite, reset
 * and verification tokens, OAuth client secrets) are hashed.
 *
 * <p>New hashes are Argon2id with the second recommended parameter set of RFC 9106, section 4:
 * 64 MiB of memory, three passes, four lanes, a 128-bit salt and a 256-bit tag. They are stored
 * with the prefix {@code {argon2}}. Hashes written before carry no prefix and are BCrypt; they
 * keep working and {@link PasswordEncoder#upgradeEncoding} reports them, so the sign-in can
 * replace a password hash once it has seen the password.
 */
public final class PasswordHashing {

	/** Memory per hash in KiB, as Argon2 counts it. */
	public static final int MEMORY_KIB = 64 * 1024;
	/** Memory per hash in bytes. */
	public static final long MEMORY_BYTES = MEMORY_KIB * 1024L;

	private static final int SALT_BYTES = 16;
	private static final int HASH_BYTES = 32;
	private static final int LANES = 4;
	private static final int PASSES = 3;
	private static final int BCRYPT_STRENGTH = 12;

	private PasswordHashing() {
	}

	/** Argon2id for new hashes; BCrypt for stored hashes with the prefix {@code {bcrypt}} or none. */
	public static PasswordEncoder encoder() {
		Argon2PasswordEncoder argon2 = new Argon2PasswordEncoder(SALT_BYTES, HASH_BYTES, LANES, MEMORY_KIB, PASSES);
		BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(BCRYPT_STRENGTH);
		DelegatingPasswordEncoder delegating = new DelegatingPasswordEncoder("argon2",
				Map.of("argon2", argon2, "bcrypt", bcrypt));
		delegating.setDefaultPasswordEncoderForMatches(bcrypt);
		return delegating;
	}
}
