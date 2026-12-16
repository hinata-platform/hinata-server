package com.ahmadre.hinata.auth.social;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The origin a nonce is bound to, as the app works it out from the server address it was given. */
class SocialNonceOriginTest {

	@Test
	void theOriginIsSchemeHostAndAnyPortThatIsNotTheDefault() {
		assertThat(SocialVerification.origin("https://Hinata.Example.org/api/")).isEqualTo("https://hinata.example.org");
		assertThat(SocialVerification.origin("https://hinata.example.org:443")).isEqualTo("https://hinata.example.org");
		assertThat(SocialVerification.origin("http://localhost:80")).isEqualTo("http://localhost");
		assertThat(SocialVerification.origin(" http://localhost:8080 ")).isEqualTo("http://localhost:8080");
		assertThat(SocialVerification.origin("https://hinata.example.org:8443/x")).isEqualTo("https://hinata.example.org:8443");
		assertThat(SocialVerification.origin("http://[::1]:8080/")).isEqualTo("http://[::1]:8080");
	}

	@Test
	void aBaseUrlWithoutAHostHasNoOrigin() {
		assertThatThrownBy(() -> SocialVerification.origin("http://hinata_server:8080"))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> SocialVerification.origin("hinata.example.org"))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
