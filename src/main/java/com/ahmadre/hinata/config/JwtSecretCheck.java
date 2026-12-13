package com.ahmadre.hinata.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

import java.nio.charset.StandardCharsets;

/**
 * Refuses to start without a real {@code HINATA_JWT_SECRET}. Tokens are signed with
 * HS512, which needs a key of at least 64 bytes; the example value of earlier versions
 * is refused as well, because it is public.
 */
public class JwtSecretCheck implements EnvironmentPostProcessor {

	private static final int MIN_BYTES = 64;
	private static final String HOW_TO = " (create one with: openssl rand -base64 64)";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		String secret = environment.getProperty("hinata.jwt.secret");
		if (secret == null || secret.isBlank()) {
			throw new IllegalStateException("HINATA_JWT_SECRET is not set" + HOW_TO);
		}
		if (secret.startsWith("change-me-change-me")) {
			throw new IllegalStateException("HINATA_JWT_SECRET is the public example value of earlier versions" + HOW_TO);
		}
		int bytes = secret.getBytes(StandardCharsets.UTF_8).length;
		if (bytes < MIN_BYTES) {
			throw new IllegalStateException("HINATA_JWT_SECRET holds " + bytes + " bytes but needs at least "
					+ MIN_BYTES + HOW_TO);
		}
	}
}
