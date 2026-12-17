package com.ahmadre.hinata.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ahmadre.hinata.user.SsoLink;
import com.ahmadre.hinata.user.User;

/** The list filters and sorts an account made by Apple or Google under that provider. */
class AdminUserSourceTest {

	@Test
	void source_accountMadeByGoogle_isGoogle() {
		Instant created = Instant.parse("2026-12-17T03:00:00Z");
		User user = User.builder().origin(User.Origin.LOCAL).createdAt(created)
				.socialLinks(List.of(new SsoLink("google", "https://accounts.google.com", "s", created))).build();

		assertThat(AdminUserService.source(user)).isEqualTo("GOOGLE");
	}

	@Test
	void source_localAccountLinkedLater_staysLocal() {
		Instant created = Instant.parse("2026-12-17T03:00:00Z");
		User user = User.builder().origin(User.Origin.LOCAL).createdAt(created)
				.socialLinks(List.of(new SsoLink("apple", "https://appleid.apple.com", "s",
						created.plusSeconds(86_400)))).build();

		assertThat(AdminUserService.source(user)).isEqualTo("LOCAL");
	}

	@Test
	void source_ssoAccount_isItsOrigin() {
		assertThat(AdminUserService.source(User.builder().origin(User.Origin.OIDC).build())).isEqualTo("OIDC");
	}
}
