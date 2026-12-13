package com.ahmadre.hinata.crypto;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Turns the hinata settings for the master key into OpenFLE settings, before anything
 * else is configured.
 *
 * <p>{@code HINATA_KMS_PROVIDER} names the active master key: {@code local} (the default)
 * derives it from {@code HINATA_DATA_SECRET}, {@code openbao} uses a key in OpenBao
 * Transit ({@code HINATA_KMS_*}). When both are configured, OpenFLE keeps both readable
 * and moves every data key to the active one at startup; that is how an installation
 * moves to OpenBao and, if need be, back. Without a usable master key the server does
 * not start. Settings made directly under {@code openfle.*} take precedence.
 */
public class HinataKeyService implements EnvironmentPostProcessor {

	static final String SOURCE = "hinataKeyService";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		Map<String, Object> openfle = settings(environment);
		environment.getPropertySources().addLast(new MapPropertySource(SOURCE, openfle));
	}

	private static Map<String, Object> settings(ConfigurableEnvironment env) {
		String provider = text(env, "hinata.kms.provider", "local").toLowerCase(Locale.ROOT);
		if (!provider.equals("local") && !provider.equals("openbao")) {
			throw new IllegalStateException("HINATA_KMS_PROVIDER is " + provider + "; use local or openbao");
		}
		String secret = text(env, "hinata.data-secret", "");
		String address = text(env, "hinata.kms.address", "");
		Map<String, Object> openfle = new LinkedHashMap<>();

		if (provider.equals("openbao") && address.isEmpty()) {
			throw new IllegalStateException("HINATA_KMS_PROVIDER is openbao, but HINATA_KMS_ADDRESS is not set");
		}
		if (provider.equals("local") && secret.isEmpty()) {
			throw new IllegalStateException("HINATA_DATA_SECRET is not set (create one with: openssl rand -base64 32),"
					+ " or use a key service with HINATA_KMS_PROVIDER=openbao and HINATA_KMS_ADDRESS");
		}
		if (!secret.isEmpty()) {
			byte[] key = HinataMasterKey.derive(secret);
			try {
				openfle.put("openfle.master-keys[0].id", HinataMasterKey.ID);
				openfle.put("openfle.master-keys[0].value", Base64.getEncoder().encodeToString(key));
			}
			finally {
				Arrays.fill(key, (byte) 0);
			}
		}
		if (!address.isEmpty()) {
			openfle.put("openfle.openbao.address", address);
			openfle.put("openfle.openbao.mount", text(env, "hinata.kms.transit-mount", "transit"));
			openfle.put("openfle.openbao.key", text(env, "hinata.kms.key-name", "hinata"));
			putIfSet(openfle, "openfle.openbao.ca-cert", text(env, "hinata.kms.ca-cert", ""));
			String auth = text(env, "hinata.kms.auth", "kubernetes").toLowerCase(Locale.ROOT);
			openfle.put("openfle.openbao.auth.method", auth);
			switch (auth) {
				case "kubernetes" -> openfle.put("openfle.openbao.auth.role", text(env, "hinata.kms.role", "hinata-server"));
				case "approle" -> {
					putIfSet(openfle, "openfle.openbao.auth.role-id", text(env, "hinata.kms.role-id", ""));
					putIfSet(openfle, "openfle.openbao.auth.secret-id-file", text(env, "hinata.kms.secret-id-file", ""));
				}
				case "token" -> putIfSet(openfle, "openfle.openbao.auth.token-file", text(env, "hinata.kms.token-file", ""));
				default -> throw new IllegalStateException("HINATA_KMS_AUTH is " + auth
						+ "; use kubernetes, approle or token");
			}
			if (provider.equals("local")) {
				openfle.put("openfle.active-master-key", HinataMasterKey.ID);
			}
		}
		return openfle;
	}

	private static void putIfSet(Map<String, Object> map, String key, String value) {
		if (!value.isEmpty()) {
			map.put(key, value);
		}
	}

	private static String text(ConfigurableEnvironment env, String key, String fallback) {
		String value = env.getProperty(key);
		return value == null || value.isBlank() ? fallback : value.strip();
	}
}
