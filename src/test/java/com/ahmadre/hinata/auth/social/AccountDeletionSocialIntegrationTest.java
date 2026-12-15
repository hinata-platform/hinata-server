package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.auth.TokenService;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * An account made or entered with Apple lets go of Apple when it is deleted (App Store Review
 * Guideline 5.1.1(v)): every grant it holds is revoked through Connect, by its owner's deletion as
 * by an administrator's, and a revoke Apple refuses does not keep the account.
 */
class AccountDeletionSocialIntegrationTest extends SocialIntegrationSupport {

	private static final String PROFILE = """
			{"provider":"apple","issuer":"https://appleid.apple.com","subject":"pw-ada","email":"ada@example.org",
			"emailVerified":true,"privateRelay":false,"name":"Ada","hostedDomain":null,
			"appleRefreshToken":"v1.sealed-app","appleClientId":"com.ahmadre.hinata"}""";

	@Autowired
	MockMvc mvc;
	@Autowired
	SettingsService settings;
	@Autowired
	UserRepository users;
	@Autowired
	TokenService tokens;
	@Autowired
	AppleTokens appleTokens;

	@BeforeEach
	void appleOffered() {
		for (String collection : List.of("server_settings", "audit_log", "users", "social_nonces",
				"social_apple_tokens")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setRequireAdminApproval(false);
		stored.getApp().setSocialAppleEnabled(true);
		settings.save(stored);
	}

	/** Ada signs in with Apple in the app, which keeps the grant Apple gave. */
	private User signedInWithApple() throws Exception {
		CONNECT.answer("/social/verify", 200, PROFILE);
		String nonce = JsonPath.read(mvc.perform(post("/api/v1/auth/social/apple/nonce"))
				.andReturn().getResponse().getContentAsString(), "$.nonce");
		mvc.perform(post("/api/v1/auth/social/apple/native").contentType(MediaType.APPLICATION_JSON)
				.content("{\"idToken\":\"t\",\"authorizationCode\":\"c\",\"nonce\":\"" + nonce + "\"}"))
				.andExpect(status().isOk());
		return users.findBySocialLink("apple", "pw-ada").orElseThrow();
	}

	private void deletesOwnAccount(User user) throws Exception {
		mvc.perform(delete("/api/v1/me").header("Authorization", "Bearer " + tokens.issue(user).accessToken())
				.contentType(MediaType.APPLICATION_JSON).content("{\"confirm\":\"DELETE\"}"))
				.andExpect(status().isNoContent());
	}

	/** Apple is let go of off the request: [check] holds within a few seconds. */
	private static void eventually(Runnable check) throws InterruptedException {
		long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
		while (true) {
			try {
				check.run();
				return;
			} catch (AssertionError ex) {
				if (System.nanoTime() > deadline) {
					throw ex;
				}
				Thread.sleep(50);
			}
		}
	}

	@Test
	void aSignInKeepsAppleGrant() throws Exception {
		User ada = signedInWithApple();

		assertThat(mongo.find(Query.query(Criteria.where("userId").is(ada.getId())), AppleToken.class))
				.singleElement().satisfies(token -> {
					assertThat(token.getClientId()).isEqualTo("com.ahmadre.hinata");
					assertThat(token.getSealed()).isEqualTo("v1.sealed-app");
				});
	}

	@Test
	void deletingOnesAccountRevokesEveryGrant() throws Exception {
		User ada = signedInWithApple();
		// The same person signed in on the web too, through the Services ID.
		appleTokens.store(ada.getId(), "com.ahmadre.hinata.web", "v1.sealed-web");
		CONNECT.answer("/social/apple/revoke", 204, "");

		deletesOwnAccount(ada);

		assertThat(users.findById(ada.getId())).isEmpty();
		eventually(() -> {
			assertThat(CONNECT.requests("/social/apple/revoke")).extracting(FakeConnect.Request::body)
					.hasSize(2)
					.anySatisfy(body -> assertThat(body).contains("v1.sealed-app"))
					.anySatisfy(body -> assertThat(body).contains("v1.sealed-web"));
			assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
		});
	}

	@Test
	void aRevokeAppleRefusesDoesNotKeepTheAccount() throws Exception {
		User ada = signedInWithApple();
		CONNECT.answer("/social/apple/revoke", 502, "{\"error\":\"social_provider_error\"}");

		deletesOwnAccount(ada);

		assertThat(users.findById(ada.getId())).isEmpty();
		eventually(() -> {
			assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
			assertThat(mongo.find(Query.query(Criteria.where("action").is(AuditAction.SOCIAL_REVOKE_FAILED)),
					AuditLog.class)).singleElement().satisfies(entry -> {
						assertThat(entry.getTargetId()).isEqualTo(ada.getId());
						assertThat(entry.getMetadata()).containsEntry("reason", "provider_error");
					});
		});
	}

	@Test
	void anAdministratorsDeletionRevokesToo() throws Exception {
		User ada = signedInWithApple();
		User admin = user("admin", Role.ADMIN);
		CONNECT.answer("/social/apple/revoke", 204, "");

		mvc.perform(delete("/api/v1/admin/users/{id}", ada.getId())
				.header("Authorization", "Bearer " + tokens.issue(admin).accessToken()))
				.andExpect(status().isNoContent());

		eventually(() -> {
			assertThat(CONNECT.requests("/social/apple/revoke")).hasSize(1);
			assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
		});
	}
}
