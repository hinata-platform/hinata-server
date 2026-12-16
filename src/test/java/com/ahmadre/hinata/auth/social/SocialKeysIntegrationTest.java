package com.ahmadre.hinata.auth.social;

import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The server's own key for social sign-in (SPEC 15.4): made once, the same ever after, stored
 * encrypted; and the {@code state} it signs for the browser path.
 */
class SocialKeysIntegrationTest extends SocialIntegrationSupport {

	@Autowired
	SocialKeys keys;
	@Autowired
	SocialKeyRepository repository;

	@Test
	void theKeyIsMadeOnceAndStaysTheSame() {
		String first = keys.pairwiseKey();

		assertThat(Base64.getDecoder().decode(first)).hasSize(32);
		assertThat(keys.pairwiseKey()).isEqualTo(first);
		// Read again from MongoDB, as after a restart.
		assertThat(new SocialKeys(repository).pairwiseKey()).isEqualTo(first);
	}

	@Test
	void theKeyIsStoredEncrypted() {
		String key = keys.pairwiseKey();

		Document stored = mongo.getCollection("social_key").find().first();
		assertThat(stored).isNotNull();
		assertThat(stored.toJson()).doesNotContain(key);
	}

	@Test
	void aSignedStateIsReadBackAndNothingElseIs() {
		String state = keys.sign("flow-123");

		assertThat(state).matches("[A-Za-z0-9._~-]{1,1024}");
		assertThat(keys.verify(state)).contains("flow-123");
		assertThat(keys.verify("flow-124" + state.substring(state.indexOf('.')))).isEmpty();
		assertThat(keys.verify(state + "x")).isEmpty();
		assertThat(keys.verify("flow-123")).isEmpty();
		assertThat(keys.verify("flow 123." + state.substring(state.indexOf('.') + 1))).isEmpty();
		assertThat(keys.verify("a".repeat(1025))).isEmpty();
		assertThat(keys.verify(null)).isEmpty();
	}
}
