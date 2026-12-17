package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.user.UserService;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * The passwords of the seeded accounts.
 *
 * <p>Locally (no {@code prod} profile) every account keeps the one demo password the store
 * screenshots and the dev setup sign in with, unless one is configured. Under {@code prod}, which
 * only seeds together with the {@code demo} profile, the three accounts people sign in with
 * ({@code admin}, {@code reviewer}, {@code moderator}) take their passwords from the configuration
 * and the start fails without them; the personas nobody signs in with get a random one per seed.
 * No password is ever logged.
 */
final class DemoPasswords {

	private static final SecureRandom RANDOM = new SecureRandom();

	private final HinataProperties.Demo demo;
	private final boolean prod;

	DemoPasswords(HinataProperties.Demo demo, boolean prod) {
		this.demo = demo;
		this.prod = prod;
	}

	/**
	 * Refuses to start under {@code prod} while a configured password is missing or shorter than
	 * {@link UserService#MIN_PASSWORD_LENGTH}; names the setting, never the value.
	 */
	void requireConfigured() {
		if (!prod) {
			return;
		}
		require("hinata.demo.admin-password", demo.getAdminPassword());
		require("hinata.demo.reviewer-password", demo.getReviewerPassword());
		require("hinata.demo.moderator-password", demo.getModeratorPassword());
	}

	private static void require(String name, String value) {
		String password = clean(value);
		if (password == null || password.length() < UserService.MIN_PASSWORD_LENGTH) {
			throw new IllegalStateException(name + " must be set (at least " + UserService.MIN_PASSWORD_LENGTH
					+ " characters) when the demo is seeded under the prod profile");
		}
	}

	String admin() {
		return configuredOr(demo.getAdminPassword());
	}

	String reviewer() {
		return configuredOr(demo.getReviewerPassword());
	}

	String moderator() {
		return configuredOr(demo.getModeratorPassword());
	}

	/** For the personas: the demo password locally, a random one under {@code prod}. */
	String persona() {
		return prod ? random() : DemoSeeder.DEMO_PASSWORD;
	}

	private String configuredOr(String configured) {
		String password = clean(configured);
		if (password != null) {
			return password;
		}
		return prod ? random() : DemoSeeder.DEMO_PASSWORD;
	}

	/** Without the line break a secret file may end in. */
	private static String clean(String value) {
		if (value == null) {
			return null;
		}
		String stripped = value.strip();
		return stripped.isEmpty() ? null : stripped;
	}

	private static String random() {
		byte[] bytes = new byte[24];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}
}
