package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.notification.ConnectEnrollments;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.SsoLink;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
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
import org.springframework.test.web.servlet.MvcResult;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The browser path (SPEC 6.2, 6.7): the start hands the browser to Connect with a signed state, the
 * callback redeems the grant once and comes back to the app that started it with a code only its
 * verifier redeems.
 */
class SocialBrowserIntegrationTest extends SocialIntegrationSupport {

	private static final String VERIFIER = "a-verifier-only-the-starting-app-knows-0123456789";
	private static final String CHALLENGE = challengeOf(VERIFIER);
	private static final String WEB = "https://app.example.org";
	/** This server's origin on every way back, so the app takes the answer only from where it started. */
	private static final String ISS = "&iss=http%3A%2F%2Flocalhost%3A8080";

	@Autowired
	MockMvc mvc;
	@Autowired
	SettingsService settings;
	@Autowired
	UserRepository users;
	@Autowired
	PasswordEncoder passwordEncoder;

	@BeforeEach
	void bothOffered() {
		for (String collection : List.of("server_settings", "audit_log", "users", "social_flows", "sessions",
				"social_link_pledges")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setRequireAdminApproval(false);
		stored.getApp().setSocialAppleEnabled(true);
		stored.getApp().setSocialGoogleEnabled(true);
		settings.save(stored);
	}

	private static String profile(String provider, String subject, String email) {
		return """
				{"provider":"%s","issuer":"https://issuer.example","subject":"%s","email":"%s","emailVerified":true,
				"privateRelay":false,"name":"Ada","hostedDomain":null,"appleRefreshToken":null,"appleClientId":null}"""
				.formatted(provider, subject, email);
	}

	/** Starts a sign-in and returns the state Connect would carry back. */
	private String start(String provider, String... params) throws Exception {
		var request = get("/api/v1/auth/social/{provider}/start", provider).param("challenge", CHALLENGE);
		for (int i = 0; i < params.length; i += 2) {
			request.param(params[i], params[i + 1]);
		}
		String location = mvc.perform(request).andExpect(status().isFound()).andReturn().getResponse()
				.getRedirectedUrl();
		assertThat(location).startsWith(CONNECT.baseUrl() + "/social/" + provider + "/authorize?sid="
				+ ConnectEnrollments.SERVER_ID + "&state=");
		return location.substring(location.indexOf("&state=") + "&state=".length());
	}

	private String callback(String... params) throws Exception {
		var request = get("/api/v1/auth/social/callback");
		for (int i = 0; i < params.length; i += 2) {
			request.param(params[i], params[i + 1]);
		}
		return mvc.perform(request).andExpect(status().isFound()).andReturn().getResponse().getRedirectedUrl();
	}

	private MvcResult exchange(String code, String verifier) throws Exception {
		return mvc.perform(post("/api/v1/auth/sso/exchange").contentType(MediaType.APPLICATION_JSON)
				.content("{\"code\":\"" + code + "\",\"verifier\":\"" + verifier + "\"}")).andReturn();
	}

	private static String codeOf(String location) {
		return URI.create(location).getRawQuery().replaceFirst("^code=", "").replace(ISS, "");
	}

	@Test
	void theStartNeedsAChallenge() throws Exception {
		mvc.perform(get("/api/v1/auth/social/apple/start")).andExpect(status().isBadRequest());
		mvc.perform(get("/api/v1/auth/social/apple/start").param("challenge", "short"))
				.andExpect(status().isBadRequest());
	}

	@Test
	void theStartReturnsOnlyToItsOwnWebApp() throws Exception {
		mvc.perform(get("/api/v1/auth/social/apple/start").param("challenge", CHALLENGE)
				.param("return", "https://evil.example")).andExpect(status().isBadRequest());
	}

	@Test
	void theStartRefusesWhatIsNotOffered() throws Exception {
		mvc.perform(get("/api/v1/auth/social/facebook/start").param("challenge", CHALLENGE))
				.andExpect(status().isNotFound());
		ServerSettings stored = settings.get();
		stored.getApp().setSocialAppleEnabled(false);
		settings.save(stored);

		// Google never without Apple, even where the switches say otherwise.
		mvc.perform(get("/api/v1/auth/social/google/start").param("challenge", CHALLENGE))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.notOffered"));
	}

	@Test
	void aSignInComesBackAsACodeOnlyTheStartingAppRedeems() throws Exception {
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple");

		String location = callback("grant", "grant-1", "state", state);

		assertThat(location).startsWith("hinata://auth-callback?code=");
		assertThat(CONNECT.requests("/social/redeem").getFirst().body()).contains("\"grant\":\"grant-1\"");
		String code = codeOf(location);
		assertThat(exchange(code, "another-verifier-of-the-right-shape-0123456789").getResponse().getStatus())
				.isEqualTo(400);
		MvcResult redeemed = exchange(code, VERIFIER);
		assertThat(redeemed.getResponse().getStatus()).isEqualTo(200);
		assertThat(redeemed.getResponse().getContentAsString()).contains("\"accessToken\"");
		assertThat(mongo.count(Query.query(Criteria.where("action").is(AuditAction.SOCIAL_SIGN_IN)), AuditLog.class))
				.isEqualTo(1);
	}

	@Test
	void theWebAppGetsItsOwnOriginBack() throws Exception {
		CONNECT.answer("/social/redeem", 200, profile("google", "g-ada", "ada@example.org"));
		String state = start("google", "return", WEB);

		assertThat(callback("grant", "grant-1", "state", state)).startsWith(WEB + "/auth-callback?code=")
				.endsWith(ISS);
	}

	@Test
	void theSameCallbackTwiceSignsInOnce() throws Exception {
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple", "return", WEB);
		callback("grant", "grant-1", "state", state);

		assertThat(callback("grant", "grant-1", "state", state)).isEqualTo(WEB + "/login?ssoError=invalidState" + ISS);
		assertThat(CONNECT.requests("/social/redeem")).hasSize(1);
		assertThat(users.count()).isEqualTo(1);
	}

	@Test
	void anErrorFromConnectUsesUpTheFlow() throws Exception {
		String state = start("apple");

		assertThat(callback("error", "forbidden", "state", state)).isEqualTo("hinata://auth-callback?error=forbidden" + ISS);
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		assertThat(callback("grant", "grant-1", "state", state)).isEqualTo("hinata://auth-callback?error=invalidState" + ISS);
		assertThat(CONNECT.requests("/social/redeem")).isEmpty();
	}

	@Test
	void cancellingIsSaidAsSuch() throws Exception {
		String state = start("apple", "return", WEB);

		assertThat(callback("error", "cancelled", "state", state)).isEqualTo(WEB + "/login?ssoError=cancelled" + ISS);
	}

	@Test
	void aStateThisServerDidNotSignLeadsNowhere() throws Exception {
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple");
		String forged = "someone-elses-flow" + state.substring(state.indexOf('.'));

		assertThat(callback("grant", "grant-1", "state", forged)).endsWith("error=invalidState" + ISS);
		assertThat(callback("grant", "grant-1")).endsWith("error=invalidState" + ISS);
		assertThat(CONNECT.requests("/social/redeem")).isEmpty();
	}

	@Test
	void aFlowLeftTooLongHasExpired() throws Exception {
		String state = start("apple");
		mongo.updateMulti(new Query(), Update.update("createdAt", Instant.now().minusSeconds(601)), "social_flows");

		assertThat(callback("grant", "grant-1", "state", state)).isEqualTo("hinata://auth-callback?error=expired" + ISS);
		assertThat(CONNECT.requests("/social/redeem")).isEmpty();
	}

	@Test
	void aProfileOfTheOtherProviderIsNotTaken() throws Exception {
		CONNECT.answer("/social/redeem", 200, profile("google", "g-ada", "ada@example.org"));
		String state = start("apple");

		assertThat(callback("grant", "grant-1", "state", state)).endsWith("error=socialFailed" + ISS);
		assertThat(users.count()).isZero();
	}

	@Test
	void connectUnreachableIsSaidAsSuch() throws Exception {
		CONNECT.answer("/social/redeem", 503, "{\"error\":\"social_unavailable\"}");
		String state = start("apple");

		assertThat(callback("grant", "grant-1", "state", state)).endsWith("error=socialUnavailable" + ISS);
	}

	@Test
	void anAddressThatIsTakenIsRefusedAndRecorded() throws Exception {
		user("ada");
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple");

		// Without a password the account cannot take the link from the sign-in (HP-71).
		assertThat(callback("grant", "grant-1", "state", state))
				.endsWith("error=ssoAccountNotLinked&linkBlocked=confirmationUnavailable&linkProvider=apple" + ISS);
		assertThat(mongo.find(Query.query(Criteria.where("action").is(AuditAction.SOCIAL_REFUSED)), AuditLog.class))
				.singleElement()
				.satisfies(entry -> assertThat(entry.getMetadata()).containsEntry("reason", "ssoAccountNotLinked")
						.containsEntry("provider", "apple"));
	}

	@Test
	void anAddressOfAnAccountWithAPasswordComesBackWithAPledge() throws Exception {
		User ada = user("ada");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())),
				Update.update("passwordHash", "{bcrypt}not-checked-here"), User.class);
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple");

		String target = callback("grant", "grant-1", "state", state);

		assertThat(target).startsWith("hinata://auth-callback?error=ssoAccountNotLinked&linkPledge=")
				.endsWith("&linkProvider=apple" + ISS);
		// Bound to the app that started the sign-in: only its verifier takes the pledge back.
		assertThat(mongo.getCollection("social_link_pledges").find().first().getString("challenge"))
				.isEqualTo(CHALLENGE);
	}

	@Test
	void onTheWebAPledgeGoesToTheCallbackOfTheSignInThatStartedIt() throws Exception {
		User ada = user("ada");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())),
				Update.update("passwordHash", "{bcrypt}not-checked-here"), User.class);
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple", "return", WEB);

		String target = callback("grant", "grant-1", "state", state);

		assertThat(target).startsWith(WEB + "/auth-callback?error=ssoAccountNotLinked&linkPledge=")
				.endsWith("&linkProvider=apple" + ISS);
	}

	@Test
	void withTwoFactorTheCodeOpensTheSecondStep() throws Exception {
		User ada = user("ada");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update()
				.set("totpEnabled", true)
				.push("socialLinks", new SsoLink("apple", "https://issuer.example", "pw-ada", Instant.now())),
				User.class);
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple");

		String code = codeOf(callback("grant", "grant-1", "state", state));

		MvcResult redeemed = exchange(code, VERIFIER);
		assertThat(redeemed.getResponse().getStatus()).isEqualTo(200);
		assertThat(redeemed.getResponse().getContentAsString()).contains("\"mfaToken\"")
				.doesNotContain("\"accessToken\":\"");
	}

	@Test
	void anInvitationTheSignInStartedFromIsCompleted() throws Exception {
		User invited = mongo.save(User.builder().email("neu@example.org").username("neu").displayName("Neu")
				.origin(User.Origin.LOCAL).active(false).emailVerified(false).invitedAt(Instant.now())
				.inviteTokenHash(passwordEncoder.encode("invite-secret"))
				.inviteExpiresAt(Instant.now().plusSeconds(3600)).build());
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-neu", "hidden@privaterelay.appleid.com"));
		String state = start("apple", "invite", invited.getId() + ".invite-secret");

		assertThat(callback("grant", "grant-1", "state", state)).contains("code=");

		User joined = users.findById(invited.getId()).orElseThrow();
		assertThat(joined.isActive()).isTrue();
		assertThat(joined.hasSocialLink("apple")).isTrue();
		assertThat(mongo.getCollection("social_flows").find().first().toJson()).doesNotContain("invite-secret");
	}

	@Test
	void aLinkFromTheBrowserMakesNoAccountAndSignsNoOneIn() throws Exception {
		CONNECT.answer("/social/redeem", 200, profile("apple", "pw-ada", "ada@example.org"));
		String state = start("apple", "link", "1");

		String location = callback("grant", "grant-1", "state", state);

		assertThat(location).startsWith("hinata://auth-callback?code=").contains("&link=1").endsWith(ISS);
		assertThat(users.count()).isZero();
		assertThat(mongo.getCollection("sessions").countDocuments()).isZero();
		// The code is for /me/social/link/complete with the account's bearer, never a sign-in.
		String code = codeOf(location).replace("&link=1", "");
		assertThat(exchange(code, VERIFIER).getResponse().getStatus()).isEqualTo(400);
	}

	@Test
	void aLinkThatFailsSaysItWasALink() throws Exception {
		String web = start("apple", "link", "1", "return", WEB);
		assertThat(callback("error", "cancelled", "state", web))
				.isEqualTo(WEB + "/auth-callback?error=cancelled&link=1" + ISS);

		String app = start("apple", "link", "1");
		assertThat(callback("error", "cancelled", "state", app))
				.isEqualTo("hinata://auth-callback?error=cancelled&link=1" + ISS);
	}

	@Test
	void aProviderWithdrawnMeanwhileRedeemsNothing() throws Exception {
		String state = start("apple");
		connectSays("{\"domainVerified\":true}");

		assertThat(callback("grant", "grant-1", "state", state))
				.isEqualTo("hinata://auth-callback?error=notOffered" + ISS);
		assertThat(CONNECT.requests("/social/redeem")).isEmpty();
	}

	private static String challengeOf(String verifier) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}
}
