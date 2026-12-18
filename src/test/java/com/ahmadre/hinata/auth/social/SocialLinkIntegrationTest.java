package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.auth.TokenService;
import com.ahmadre.hinata.me.RecoveryCodeService;
import com.ahmadre.hinata.me.RefreshSession;
import com.ahmadre.hinata.me.TotpService;
import com.ahmadre.hinata.notification.Notification;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Linking Apple or Google from inside an account and letting go of it (SPEC 6.5): confirmed with
 * what the account already has, never for SSO accounts, never a subject another account holds,
 * and never the last way in.
 */
class SocialLinkIntegrationTest extends SocialIntegrationSupport {

	private static final String PASSWORD = "correct horse battery";
	private static final String APPLE = """
			{"provider":"apple","issuer":"https://appleid.apple.com","subject":"pw-ada","email":"ada@privaterelay.appleid.com",
			"emailVerified":true,"privateRelay":true,"name":null,"hostedDomain":null,
			"appleRefreshToken":"v1.sealed","appleClientId":"com.ahmadre.hinata"}""";

	@Autowired
	MockMvc mvc;
	@Autowired
	SettingsService settings;
	@Autowired
	UserRepository users;
	@Autowired
	TokenService tokens;
	@Autowired
	PasswordEncoder passwordEncoder;
	@Autowired
	TotpService totp;
	@Autowired
	RecoveryCodeService recoveryCodes;
	@Autowired
	SocialLinkCodes linkCodes;

	@BeforeEach
	void appleAndGoogleOffered() {
		for (String collection : List.of("server_settings", "audit_log", "users", "social_nonces", "notifications",
				"social_apple_tokens", "social_link_codes", "sessions", "social_link_attempts")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setSocialAppleEnabled(true);
		stored.getApp().setSocialGoogleEnabled(true);
		settings.save(stored);
	}

	private User withPassword(String username) {
		User user = user(username);
		user.setPasswordHash(passwordEncoder.encode(PASSWORD));
		return mongo.save(user);
	}

	private String bearer(User user) {
		return "Bearer " + tokens.issue(user).accessToken();
	}

	private String nonce() throws Exception {
		String body = mvc.perform(post("/api/v1/auth/social/apple/nonce")).andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.nonce");
	}

	private ResultActions link(User user, String confirmation) throws Exception {
		return link(user, bearer(user), confirmation);
	}

	private ResultActions link(User user, String authorization, String confirmation) throws Exception {
		String body = "{\"idToken\":\"id.token\",\"authorizationCode\":\"code-1\",\"nonce\":\"" + nonce() + "\""
				+ (confirmation.isEmpty() ? "" : "," + confirmation) + "}";
		return mvc.perform(post("/api/v1/me/social/apple").header("Authorization", authorization)
				.contentType(MediaType.APPLICATION_JSON).content(body));
	}

	/** A bearer for a session of [user] that began at [began]. */
	private String bearerSince(User user, Instant began) {
		RefreshSession session = mongo.save(RefreshSession.builder().userId(user.getId()).createdAt(began)
				.lastActiveAt(began).expiresAt(began.plus(Duration.ofDays(30))).build());
		return "Bearer " + tokens.issue(user, session.getId()).accessToken();
	}

	/** [username] without a password, with an authenticator set up at [enabledAt]; its recovery codes. */
	private List<String> withAuthenticator(User user, Instant enabledAt) {
		user.setTotpEnabled(true);
		user.setTotpSecret(totp.newSecret());
		user.setTotpEnabledAt(enabledAt);
		List<String> codes = totp.newRecoveryCodes();
		user.setRecoveryCodeHashes(new java.util.ArrayList<>(recoveryCodes.hashAll(codes)));
		mongo.save(user);
		return codes;
	}

	private static String password(String password) {
		return "\"password\":\"" + password + "\"";
	}

	private User reloaded(User user) {
		return users.findById(user.getId()).orElseThrow();
	}

	private List<AuditLog> audits(AuditAction action) {
		return mongo.find(Query.query(Criteria.where("action").is(action)), AuditLog.class);
	}

	private List<Notification> alerts(User user) {
		return mongo.find(Query.query(Criteria.where("userId").is(user.getId())
				.and("type").is(Notification.Type.SECURITY_ALERT)), Notification.class);
	}

	private static String challengeOf(String verifier) throws Exception {
		byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
		return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
	}

	@Test
	void thePasswordConfirmsALink() throws Exception {
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);

		link(ada, password(PASSWORD)).andExpect(status().isOk())
				.andExpect(jsonPath("$.links[0].provider").value("apple"))
				.andExpect(jsonPath("$.passwordSet").value(true));

		assertThat(reloaded(ada).hasSocialLink("apple")).isTrue();
		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isEqualTo(1);
		assertThat(audits(AuditAction.SOCIAL_LINKED)).singleElement()
				.satisfies(entry -> assertThat(entry.getMetadata()).containsEntry("provider", "apple"));
		assertThat(alerts(ada)).hasSize(1);
		// The address Apple sends does not replace the account's own.
		assertThat(reloaded(ada).getEmail()).isEqualTo("ada@example.org");
	}

	@Test
	void theDataReportNamesTheLinks() throws Exception {
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);
		link(ada, password(PASSWORD)).andExpect(status().isOk());

		mvc.perform(get("/api/v1/me/export").header("Authorization", bearer(ada)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.profile.socialLinks[0].provider").value("apple"))
				.andExpect(jsonPath("$.profile.socialLinks[0].subject").value("pw-ada"))
				.andExpect(jsonPath("$.profile.passwordSet").value(true))
				.andExpect(jsonPath("$.profile.appleGrants[0].clientId").value("com.ahmadre.hinata"))
				.andExpect(jsonPath("$.profile.appleGrants[0].createdAt").isNotEmpty())
				.andExpect(jsonPath("$.profile.appleGrants[0].sealed").doesNotExist());
	}

	@Test
	void withoutAPasswordAnEarlierAuthenticatorConfirmsALink() throws Exception {
		User ada = user("ada");
		// An address at Apple's relay, with this server's sender not registered there: the mail
		// waits, the notice in the app does not.
		ada.setEmail("ada@privaterelay.appleid.com");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		connectSays("{\"domainVerified\":true,\"socialApple\":true,\"socialGoogle\":true}");
		CONNECT.answer("/social/verify", 200, APPLE);

		link(ada, bearerSince(ada, Instant.now().minus(Duration.ofHours(1))),
				"\"totpCode\":\"" + codes.getFirst() + "\"").andExpect(status().isOk());

		assertThat(reloaded(ada).hasSocialLink("apple")).isTrue();
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size() - 1);
		assertThat(alerts(ada)).hasSize(1);
	}

	@Test
	void anAuthenticatorSetUpInThisSessionConfirmsNothing() throws Exception {
		User ada = user("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofMinutes(5)));
		String code = "\"totpCode\":\"" + codes.getFirst() + "\"";

		link(ada, bearerSince(ada, Instant.now().minus(Duration.ofHours(1))), code)
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationUnavailable"));
		// A token without a session cannot say when it began.
		link(ada, code).andExpect(status().isConflict());
		assertThat(CONNECT.requests("/social/verify")).isEmpty();
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size());
	}

	@Test
	void anAccountWithAPasswordConfirmsWithItOnly() throws Exception {
		User ada = withPassword("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));

		link(ada, bearerSince(ada, Instant.now()), "\"totpCode\":\"" + codes.getFirst() + "\"")
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationRequired"))
				.andExpect(jsonPath("$.details.methods").value("password"));
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size());
	}

	private void localSignInOff() {
		ServerSettings stored = settings.get();
		stored.getApp().setLocalAuthEnabled(false);
		settings.save(stored);
	}

	@Test
	void withLocalSignInOffThePasswordConfirmsNoLink() throws Exception {
		User ada = withPassword("ada");
		localSignInOff();

		link(ada, password(PASSWORD)).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationUnavailable"));
		assertThat(CONNECT.requests("/social/verify")).isEmpty();
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
	}

	@Test
	void withLocalSignInOffAnEarlierAuthenticatorConfirmsInsteadOfThePassword() throws Exception {
		User ada = withPassword("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		localSignInOff();
		connectSays("{\"domainVerified\":true,\"socialApple\":true,\"socialGoogle\":true}");
		CONNECT.answer("/social/verify", 200, APPLE);
		String since = bearerSince(ada, Instant.now().minus(Duration.ofHours(1)));

		link(ada, since, password(PASSWORD)).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationRequired"))
				.andExpect(jsonPath("$.details.methods").value("totp"));
		link(ada, since, "\"totpCode\":\"" + codes.getFirst() + "\"").andExpect(status().isOk());

		assertThat(reloaded(ada).hasSocialLink("apple")).isTrue();
	}

	@Test
	void tooManyWrongConfirmationsStopTheGuessing() throws Exception {
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);

		int refused = 0;
		while (refused < 20) {
			int status = link(ada, password("wrong")).andReturn().getResponse().getStatus();
			if (status == 429) {
				break;
			}
			assertThat(status).isEqualTo(403);
			refused++;
		}
		assertThat(refused).isBetween(1, 19);
		link(ada, password(PASSWORD)).andExpect(status().isTooManyRequests());
		assertThat(reloaded(ada).getSocialLinks()).isEmpty();
	}

	@Test
	void aWrongPasswordLinksNothing() throws Exception {
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);

		CONNECT.answer("/social/apple/revoke", 204, "");
		link(ada, password("wrong")).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationFailed"));

		assertThat(reloaded(ada).getSocialLinks()).isEmpty();
		assertThat(audits(AuditAction.SOCIAL_REFUSED)).hasSize(1);
		// The grant Apple gave for the refused link is let go of, off the request.
		long deadline = System.currentTimeMillis() + 10_000;
		while (CONNECT.requests("/social/apple/revoke").isEmpty() && System.currentTimeMillis() < deadline) {
			Thread.sleep(50);
		}
		assertThat(CONNECT.requests("/social/apple/revoke")).singleElement()
				.satisfies(request -> assertThat(request.body()).contains("v1.sealed"));
		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
	}

	@Test
	void withoutAConfirmationTheAppIsToldWhatCounts() throws Exception {
		User ada = withPassword("ada");

		link(ada, "").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationRequired"))
				.andExpect(jsonPath("$.details.methods").value("password"));
		assertThat(CONNECT.requests("/social/verify")).isEmpty();
	}

	@Test
	void anAccountWithNeitherPasswordNorAuthenticatorCannotConfirm() throws Exception {
		User ada = user("ada");

		link(ada, password(PASSWORD)).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationUnavailable"));
	}

	@Test
	void anSsoAccountLinksNothing() throws Exception {
		User ada = withPassword("ada");
		ada.setOrigin(User.Origin.OIDC);
		ada = mongo.save(ada);

		link(ada, password(PASSWORD)).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.social.linkNotAllowed"));
	}

	@Test
	void aSubjectAnotherAccountHoldsIsRefused() throws Exception {
		User grace = user("grace");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(grace.getId())), new Update()
				.push("socialLinks", new SsoLink("apple", "https://appleid.apple.com", "pw-ada", Instant.now())),
				User.class);
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);

		link(ada, password(PASSWORD)).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.linkedElsewhere"));
		assertThat(reloaded(ada).getSocialLinks()).isEmpty();
	}

	@Test
	void theLastWayInStays() throws Exception {
		User ada = user("ada");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update()
				.push("socialLinks", new SsoLink("apple", "https://appleid.apple.com", "pw-ada", Instant.now())),
				User.class);

		mvc.perform(delete("/api/v1/me/social/apple").header("Authorization", bearer(ada)))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.lastWayIn"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isTrue();

		mvc.perform(delete("/api/v1/me/social/google").header("Authorization", bearer(ada)))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.details.code").value("error.social.notLinked"));
	}

	@Test
	void lettingGoOfAppleRevokesItsGrant() throws Exception {
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);
		link(ada, password(PASSWORD)).andExpect(status().isOk());
		CONNECT.answer("/social/apple/revoke", 204, "");

		mvc.perform(delete("/api/v1/me/social/apple").header("Authorization", bearer(ada)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.links").isEmpty());

		assertThat(CONNECT.requests("/social/apple/revoke")).singleElement()
				.satisfies(request -> assertThat(request.body()).contains("\"appleRefreshToken\":\"v1.sealed\""));
		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
		assertThat(reloaded(ada).getSocialLinks()).isEmpty();
		assertThat(audits(AuditAction.SOCIAL_UNLINKED)).hasSize(1);
		assertThat(alerts(ada)).hasSize(2);
	}

	@Test
	void aRevokeAppleRefusesStillLetsGo() throws Exception {
		User ada = withPassword("ada");
		CONNECT.answer("/social/verify", 200, APPLE);
		link(ada, password(PASSWORD)).andExpect(status().isOk());
		CONNECT.answer("/social/apple/revoke", 503, "{\"error\":\"social_unavailable\"}");

		mvc.perform(delete("/api/v1/me/social/apple").header("Authorization", bearer(ada)))
				.andExpect(status().isOk());

		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isZero();
		assertThat(audits(AuditAction.SOCIAL_REVOKE_FAILED)).singleElement()
				.satisfies(entry -> assertThat(entry.getTargetId()).isEqualTo(ada.getId()));
	}

	@Test
	void aBrowserLinkCompletesWithItsVerifier() throws Exception {
		User ada = withPassword("ada");
		SocialProfile profile = new SocialProfile("google", "https://accounts.google.com", "pw-ada-g",
				"ada@example.org", true, false, "Ada", null, null, null);
		String verifier = "v".repeat(43);
		String code = linkCodes.issue(profile, challengeOf(verifier));

		mvc.perform(post("/api/v1/me/social/link/complete").header("Authorization", bearer(ada))
				.contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + code + "\",\"verifier\":\""
						+ verifier + "\"," + password(PASSWORD) + "}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.links[0].provider").value("google"));
		assertThat(reloaded(ada).hasSocialLink("google")).isTrue();
	}

	@Test
	void aSlippedInLinkCodeBindsNothing() throws Exception {
		User ada = withPassword("ada");
		SocialProfile profile = new SocialProfile("google", "https://accounts.google.com", "pw-mallory",
				"mallory@example.org", true, false, "Mallory", null, null, null);
		String code = linkCodes.issue(profile, challengeOf("m".repeat(43)));
		String completion = "{\"code\":\"" + code + "\",\"verifier\":\"" + "x".repeat(43) + "\","
				+ password(PASSWORD) + "}";

		// Without the account's bearer nothing is reached at all.
		mvc.perform(post("/api/v1/me/social/link/complete").contentType(MediaType.APPLICATION_JSON)
				.content(completion)).andExpect(status().isUnauthorized());
		// With it, but without the verifier of the challenge, the code is refused.
		mvc.perform(post("/api/v1/me/social/link/complete").header("Authorization", bearer(ada))
				.contentType(MediaType.APPLICATION_JSON).content(completion))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.linkCodeInvalid"));

		assertThat(reloaded(ada).getSocialLinks()).isEmpty();
	}

	@Test
	void theStatusSaysWhatCanBeLinked() throws Exception {
		User ada = user("ada");

		mvc.perform(get("/api/v1/me/social").header("Authorization", bearer(ada)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.links").isEmpty())
				.andExpect(jsonPath("$.passwordSet").value(false))
				.andExpect(jsonPath("$.offered[0]").value("apple"))
				.andExpect(jsonPath("$.offered[1]").value("google"));
	}
}
