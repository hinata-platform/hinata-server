package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.SsoLink;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The native path (SPEC 6.3, 6.7 point 1): the app asks this server for a nonce, has Apple or
 * Google put it into the ID token, and hands the token in; Connect checks it against exactly that
 * nonce, which this server accepts once.
 */
class SocialNativeIntegrationTest extends SocialIntegrationSupport {

	private static final String PROFILE = """
			{"provider":"apple","issuer":"https://appleid.apple.com","subject":"pw-ada","email":"ada@example.org",
			"emailVerified":true,"privateRelay":false,"name":"Ada","hostedDomain":null,
			"appleRefreshToken":"v1.sealed","appleClientId":"com.ahmadre.hinata"}""";

	@Autowired
	MockMvc mvc;
	@Autowired
	SettingsService settings;
	@Autowired
	UserRepository users;
	@Autowired
	PasswordEncoder passwordEncoder;

	@BeforeEach
	void appleOffered() {
		for (String collection : List.of("server_settings", "audit_log", "users", "social_nonces", "social_apple_tokens")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setRequireAdminApproval(false);
		stored.getApp().setSocialAppleEnabled(true);
		settings.save(stored);
	}

	private String nonce(String provider) throws Exception {
		String body = mvc.perform(post("/api/v1/auth/social/{provider}/nonce", provider))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.nonce");
	}

	private ResultActions signIn(String provider, String json) throws Exception {
		return mvc.perform(post("/api/v1/auth/social/{provider}/native", provider)
				.contentType(MediaType.APPLICATION_JSON).content(json));
	}

	private static String apple(String nonce) {
		return "{\"idToken\":\"id.token.value\",\"authorizationCode\":\"code-1\",\"nonce\":\"" + nonce
				+ "\",\"name\":\"Ada Lovelace\"}";
	}

	@Test
	void aCheckedTokenSignsIn() throws Exception {
		CONNECT.answer("/social/verify", 200, PROFILE);
		String nonce = nonce("apple");

		signIn("apple", apple(nonce)).andExpect(status().isOk())
				.andExpect(jsonPath("$.mfaRequired").value(false))
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.user.email").value("ada@example.org"));

		// Connect checks the token for the nonce bound to this server's origin, never the bare one.
		byte[] bound = MessageDigest.getInstance("SHA-256")
				.digest((nonce + "|http://localhost:8080").getBytes(StandardCharsets.UTF_8));
		assertThat(CONNECT.requests("/social/verify").getFirst().body())
				.contains("\"nonce\":\"" + Base64.getUrlEncoder().withoutPadding().encodeToString(bound) + "\"")
				.doesNotContain(nonce)
				.contains("\"authorizationCode\":\"code-1\"").contains("\"idToken\":\"id.token.value\"");
	}

	@Test
	void aNonceServesOnce() throws Exception {
		CONNECT.answer("/social/verify", 200, PROFILE);
		String nonce = nonce("apple");
		signIn("apple", apple(nonce)).andExpect(status().isOk());

		signIn("apple", apple(nonce)).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.invalidNonce"));
		signIn("apple", apple("never-issued")).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.invalidNonce"));
		assertThat(CONNECT.requests("/social/verify")).hasSize(1);
	}

	@Test
	void aNonceForOneProviderIsNotTakenForTheOther() throws Exception {
		ServerSettings stored = settings.get();
		stored.getApp().setSocialGoogleEnabled(true);
		settings.save(stored);
		String nonce = nonce("apple");

		signIn("google", "{\"idToken\":\"t\",\"nonce\":\"" + nonce + "\"}").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.invalidNonce"));
	}

	@Test
	void anOldNonceHasExpired() throws Exception {
		String nonce = nonce("apple");
		mongo.updateMulti(new Query(), Update.update("createdAt", Instant.now().minusSeconds(301)), "social_nonces");

		signIn("apple", apple(nonce)).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.invalidNonce"));
	}

	@Test
	void appleWithoutItsCodeIsIncomplete() throws Exception {
		String nonce = nonce("apple");

		signIn("apple", "{\"idToken\":\"t\",\"nonce\":\"" + nonce + "\"}").andExpect(status().isBadRequest());
		assertThat(CONNECT.requests("/social/verify")).isEmpty();
	}

	@Test
	void whatConnectRefusesIsSaidAsACode() throws Exception {
		CONNECT.answer("/social/verify", 400, "{\"error\":\"social_nonce_mismatch\"}");
		signIn("apple", apple(nonce("apple"))).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.failed"))
				.andExpect(jsonPath("$.details.reason").value("nonce_mismatch"));

		CONNECT.answer("/social/verify", 503, "{\"error\":\"social_unavailable\"}");
		signIn("apple", apple(nonce("apple"))).andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.details.code").value("error.social.unavailable"));

		// Connect does not take this server's credentials: nothing the person can fix.
		CONNECT.answer("/social/verify", 401, "{\"error\":\"social_unauthorized\"}");
		signIn("apple", apple(nonce("apple"))).andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.details.code").value("error.social.unavailable"));

		// Apple or Google did not answer Connect: nothing wrong with the token.
		CONNECT.answer("/social/verify", 502, "{\"error\":\"social_provider_error\"}");
		signIn("apple", apple(nonce("apple"))).andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.details.code").value("error.social.unavailable"));

		CONNECT.answer("/social/verify", 429, "{\"error\":\"social_rate_limited\"}");
		signIn("apple", apple(nonce("apple"))).andExpect(status().isTooManyRequests())
				.andExpect(jsonPath("$.details.code").value("error.social.unavailable"));
		assertThat(users.count()).isZero();
	}

	@Test
	void whatIsNotOfferedGetsNoNonce() throws Exception {
		mvc.perform(post("/api/v1/auth/social/google/nonce")).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.notOffered"));
		signIn("google", "{\"idToken\":\"t\",\"nonce\":\"n\"}").andExpect(status().isConflict());
		mvc.perform(post("/api/v1/auth/social/facebook/nonce")).andExpect(status().isNotFound());
	}

	@Test
	void withTwoFactorOnlyTheSecondStepComesBack() throws Exception {
		User ada = user("ada");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update()
				.set("totpEnabled", true)
				.push("socialLinks", new SsoLink("apple", "https://appleid.apple.com", "pw-ada", Instant.now())),
				User.class);
		CONNECT.answer("/social/verify", 200, PROFILE);

		signIn("apple", apple(nonce("apple"))).andExpect(status().isOk())
				.andExpect(jsonPath("$.mfaRequired").value(true))
				.andExpect(jsonPath("$.mfaToken").isNotEmpty())
				.andExpect(jsonPath("$.accessToken").doesNotExist());
	}

	@Test
	void aRefusalSaysWhyAndLetsGoOfAGrantNoAccountKeeps() throws Exception {
		user("ada");
		CONNECT.answer("/social/verify", 200, PROFILE);
		CONNECT.answer("/social/apple/revoke", 204, "");

		signIn("apple", apple(nonce("apple"))).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoAccountNotLinked"));

		long deadline = System.currentTimeMillis() + 10_000;
		while (CONNECT.requests("/social/apple/revoke").isEmpty() && System.currentTimeMillis() < deadline) {
			Thread.sleep(50);
		}
		assertThat(CONNECT.requests("/social/apple/revoke")).singleElement()
				.satisfies(request -> assertThat(request.body()).contains("v1.sealed"));
		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
	}

	@Test
	void anInvitationIsCompletedNatively() throws Exception {
		User invited = mongo.save(User.builder().email("neu@example.org").username("neu").displayName("Neu")
				.origin(User.Origin.LOCAL).active(false).emailVerified(false).invitedAt(Instant.now())
				.inviteTokenHash(passwordEncoder.encode("invite-secret"))
				.inviteExpiresAt(Instant.now().plusSeconds(3600)).build());
		CONNECT.answer("/social/verify", 200, PROFILE.replace("ada@example.org", "hidden@privaterelay.appleid.com"));

		signIn("apple", "{\"idToken\":\"t\",\"authorizationCode\":\"c\",\"nonce\":\"" + nonce("apple")
				+ "\",\"invite\":\"" + invited.getId() + ".invite-secret\"}").andExpect(status().isOk());

		User joined = users.findById(invited.getId()).orElseThrow();
		assertThat(joined.isActive()).isTrue();
		assertThat(joined.hasSocialLink("apple")).isTrue();
		assertThat(users.count()).isEqualTo(1);
	}

	@Test
	void anAccountWaitingForApprovalKeepsItsGrant() throws Exception {
		ServerSettings stored = settings.get();
		stored.getApp().setRequireAdminApproval(true);
		settings.save(stored);
		CONNECT.answer("/social/verify", 200, PROFILE);

		signIn("apple", apple(nonce("apple"))).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("pendingApproval"));

		User waiting = users.findBySocialLink("apple", "pw-ada").orElseThrow();
		assertThat(mongo.find(Query.query(Criteria.where("userId").is(waiting.getId())), AppleToken.class))
				.singleElement().satisfies(token -> assertThat(token.getSealed()).isEqualTo("v1.sealed"));
		assertThat(CONNECT.requests("/social/apple/revoke")).isEmpty();
	}
}
