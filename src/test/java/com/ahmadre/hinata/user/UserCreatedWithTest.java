package com.ahmadre.hinata.user;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Which provider made an account, read from when its links were made. */
class UserCreatedWithTest {

	private static final Instant CREATED = Instant.parse("2026-12-17T03:00:00Z");

	private static SsoLink link(String provider, Instant at) {
		return new SsoLink(provider, "https://" + provider + ".example", "sub-" + provider, at);
	}

	@Test
	void createdWith_linkMadeWithTheAccount_isThatProvider() {
		User user = User.builder().origin(User.Origin.LOCAL).createdAt(CREATED)
				.socialLinks(List.of(link("apple", CREATED.plusMillis(3)))).build();

		assertThat(user.createdWith()).isEqualTo("apple");
		assertThat(user.socialProviders()).containsExactly("apple");
	}

	@Test
	void createdWith_linkMadeLater_isNull() {
		User user = User.builder().origin(User.Origin.LOCAL).createdAt(CREATED)
				.socialLinks(List.of(link("google", CREATED.plus(Duration.ofDays(2))))).build();

		assertThat(user.createdWith()).isNull();
		assertThat(user.socialProviders()).containsExactly("google");
	}

	@Test
	void createdWith_invitedAccount_isNull() {
		User user = User.builder().origin(User.Origin.LOCAL).createdAt(CREATED).invitedAt(CREATED)
				.socialLinks(List.of(link("apple", CREATED))).build();

		assertThat(user.createdWith()).isNull();
	}

	@Test
	void createdWith_withoutLinks_isNull() {
		User user = User.builder().origin(User.Origin.LOCAL).createdAt(CREATED).build();

		assertThat(user.createdWith()).isNull();
		assertThat(user.socialProviders()).isEmpty();
	}
}
