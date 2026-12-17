package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.config.HinataProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoPasswordsTest {

	private static HinataProperties.Demo demo(String admin, String reviewer, String moderator) {
		HinataProperties.Demo demo = new HinataProperties.Demo();
		demo.setAdminPassword(admin);
		demo.setReviewerPassword(reviewer);
		demo.setModeratorPassword(moderator);
		return demo;
	}

	@Test
	void underProdEveryPasswordIsRequiredAndNamedWithoutItsValue() {
		DemoPasswords missing = new DemoPasswords(demo("admin-pass-123", null, "moderator-pass-1"), true);
		assertThatThrownBy(missing::requireConfigured).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("hinata.demo.reviewer-password")
				.hasMessageNotContaining("admin-pass-123")
				.hasMessageNotContaining("moderator-pass-1");

		DemoPasswords tooShort = new DemoPasswords(demo("admin-pass-123", "short", "moderator-pass-1"), true);
		assertThatThrownBy(tooShort::requireConfigured).hasMessageContaining("hinata.demo.reviewer-password")
				.hasMessageNotContaining("short\"");
	}

	@Test
	void underProdTheConfiguredPasswordsAreUsedWithoutATrailingLineBreak() {
		DemoPasswords passwords = new DemoPasswords(
				demo("admin-pass-123\n", "reviewer-pass-12", "moderator-pass-1"), true);
		passwords.requireConfigured();

		assertThat(passwords.admin()).isEqualTo("admin-pass-123");
		assertThat(passwords.reviewer()).isEqualTo("reviewer-pass-12");
		assertThat(passwords.moderator()).isEqualTo("moderator-pass-1");
	}

	@Test
	void underProdThePersonasGetARandomPasswordEachTime() {
		DemoPasswords passwords = new DemoPasswords(demo("a", "b", "c"), true);

		assertThat(passwords.persona()).isNotEqualTo(DemoSeeder.DEMO_PASSWORD)
				.hasSizeGreaterThanOrEqualTo(20)
				.isNotEqualTo(passwords.persona());
	}

	@Test
	void locallyTheDemoPasswordStaysTheFallback() {
		DemoPasswords passwords = new DemoPasswords(demo(null, " ", null), false);
		passwords.requireConfigured();

		assertThat(passwords.admin()).isEqualTo(DemoSeeder.DEMO_PASSWORD);
		assertThat(passwords.reviewer()).isEqualTo(DemoSeeder.DEMO_PASSWORD);
		assertThat(passwords.persona()).isEqualTo(DemoSeeder.DEMO_PASSWORD);
	}
}
