package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.me.RecoveryCodeService;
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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.ahmadre.hinata.auth.sso.SsoHandoffService.challengeOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Linking Apple or Google from the sign-in (HP-71): a sign-in whose address belongs to an account
 * it is not linked to hands out a pledge; the account's own sign-in, the second step included,
 * redeems it once, within ten minutes, for that account only, while the provider is offered and
 * no other account holds the subject.
 */
class SocialLinkPledgeIntegrationTest extends SocialIntegrationSupport {

	private static final String PASSWORD = "correct horse battery";
	/** What the app that starts the Apple sign-in keeps to itself. */
	private static final String VERIFIER = "the-verifier-only-the-starting-app-holds-0123456789";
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
	@Autowired
	TotpService totp;
	@Autowired
	RecoveryCodeService recoveryCodes;
	@Autowired
	SocialLinkPledges pledges;
	@Autowired
	com.ahmadre.hinata.auth.TokenService tokens;

	@BeforeEach
	void appleOffered() {
		for (String collection : List.of("server_settings", "audit_log", "users", "social_nonces", "notifications",
				"social_apple_tokens", "social_link_pledges", "sessions", "login_attempts")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setRequireAdminApproval(false);
		stored.getApp().setSocialAppleEnabled(true);
		settings.save(stored);
		CONNECT.answer("/social/verify", 200, PROFILE);
		CONNECT.answer("/social/apple/revoke", 204, "");
	}

	private User account(String username) {
		return mongo.save(User.builder().username(username).email(username + "@example.org").displayName(username)
				.roles(new java.util.HashSet<>(List.of(com.ahmadre.hinata.user.Role.MEMBER)))
				.origin(User.Origin.LOCAL).active(true).emailVerified(true)
				.passwordHash(passwordEncoder.encode(PASSWORD)).build());
	}

	private String nonce() throws Exception {
		String body = mvc.perform(post("/api/v1/auth/social/apple/nonce")).andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.nonce");
	}

	private ResultActions appleSignIn() throws Exception {
		return appleSignIn(challengeOf(VERIFIER));
	}

	private ResultActions appleSignIn(String linkChallenge) throws Exception {
		return mvc.perform(post("/api/v1/auth/social/apple/native").contentType(MediaType.APPLICATION_JSON)
				.content("{\"idToken\":\"id.token.value\",\"authorizationCode\":\"code-1\",\"nonce\":\"" + nonce()
						+ "\"" + (linkChallenge == null ? "" : ",\"linkChallenge\":\"" + linkChallenge + "\"") + "}"));
	}

	/** The pledge a refused Apple sign-in hands out. */
	private String pledge() throws Exception {
		String body = appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoAccountNotLinked"))
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.details.linkPledge");
	}

	private ResultActions login(String identifier, String password, String pledge) throws Exception {
		return login(identifier, password, pledge, VERIFIER);
	}

	private ResultActions login(String identifier, String password, String pledge, String verifier)
			throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"identifier\":\"" + identifier + "\",\"password\":\"" + password + "\""
						+ (pledge == null ? "" : ",\"linkPledge\":\"" + pledge + "\"")
						+ (verifier == null ? "" : ",\"linkVerifier\":\"" + verifier + "\"") + "}"));
	}

	private User reloaded(User user) {
		return users.findById(user.getId()).orElseThrow();
	}

	private List<AuditLog> audits(AuditAction action) {
		return mongo.find(Query.query(Criteria.where("action").is(action)), AuditLog.class);
	}

	private void awaitRevocations(int count) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 10_000;
		while (CONNECT.requests("/social/apple/revoke").size() < count && System.currentTimeMillis() < deadline) {
			Thread.sleep(50);
		}
	}

	@Test
	void theAccountsOwnSignInLinksThePledgedProvider() throws Exception {
		User ada = account("ada");

		String pledge = pledge();

		// Only the hash is kept, and the grant waits in the pledge: nothing is revoked yet.
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isOne();
		assertThat(mongo.getCollection("social_link_pledges").find().first().getString("_id"))
				.isNotEqualTo(pledge).isEqualTo(SocialLinkPledges.hash(pledge));
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
		assertThat(audits(AuditAction.SOCIAL_REFUSED)).singleElement()
				.satisfies(entry -> assertThat(entry.getMetadata()).containsEntry("link", "offered"));

		login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.linkedProvider").value("apple"))
				.andExpect(jsonPath("$.linkRefused").doesNotExist());

		assertThat(reloaded(ada).getSocialLinks()).singleElement()
				.satisfies(link -> assertThat(link.subject()).isEqualTo("pw-ada"));
		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isOne();
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
		assertThat(audits(AuditAction.SOCIAL_LINKED)).singleElement()
				.satisfies(entry -> assertThat(entry.getMetadata()).containsEntry("via", "signIn"));
		assertThat(mongo.find(Query.query(Criteria.where("userId").is(ada.getId())
				.and("type").is(Notification.Type.SECURITY_ALERT)), Notification.class)).isNotEmpty();
		assertThat(CONNECT.requests("/social/apple/revoke")).isEmpty();

		// From now on Apple signs in.
		appleSignIn().andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").isNotEmpty());
	}

	@Test
	void withTwoFactorOnlyTheSecondStepRedeemsIt() throws Exception {
		User ada = account("ada");
		ada.setTotpEnabled(true);
		ada.setTotpSecret(totp.newSecret());
		ada.setTotpEnabledAt(Instant.now());
		List<String> codes = totp.newRecoveryCodes();
		ada.setRecoveryCodeHashes(new ArrayList<>(recoveryCodes.hashAll(codes)));
		mongo.save(ada);
		String pledge = pledge();

		String body = login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.mfaRequired").value(true))
				.andExpect(jsonPath("$.linkedProvider").doesNotExist())
				.andReturn().getResponse().getContentAsString();
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isOne();

		String mfaToken = JsonPath.read(body, "$.mfaToken");
		mvc.perform(post("/api/v1/auth/2fa").contentType(MediaType.APPLICATION_JSON)
				.content("{\"mfaToken\":\"" + mfaToken + "\",\"code\":\"" + codes.getFirst() + "\",\"linkPledge\":\""
						+ pledge + "\",\"linkVerifier\":\"" + VERIFIER + "\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.linkedProvider").value("apple"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isTrue();
	}

	@Test
	void aWrongPasswordLeavesThePledgeAndItServesOnce() throws Exception {
		User ada = account("ada");
		String pledge = pledge();

		login("ada", "wrong password here", pledge).andExpect(status().isUnauthorized());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isOne();

		login("ada", PASSWORD, pledge).andExpect(jsonPath("$.linkedProvider").value("apple"));
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update().unset("socialLinks"),
				User.class);

		login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.linkRefused").value("expired"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
	}

	@Test
	void onlyTheVerifierOfTheAppThatStartedItRedeemsThePledge() throws Exception {
		User ada = account("ada");
		String pledge = pledge();

		// A pledge that reached another device, which never started this sign-in, links nothing.
		login("ada", PASSWORD, pledge, "another-device-has-its-own-verifier-0123456789abc")
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.linkRefused").value("expired"));
		login("ada", PASSWORD, pledge, null).andExpect(jsonPath("$.linkRefused").value("expired"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isOne();

		login("ada", PASSWORD, pledge).andExpect(jsonPath("$.linkedProvider").value("apple"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isTrue();
	}

	@Test
	void anAppThatSendsNoChallengeIsOfferedNoPledge() throws Exception {
		account("ada");

		appleSignIn(null).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoAccountNotLinked"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}

	@Test
	void theSameAppleIdLinkedMeanwhileKeepsItsGrant() throws Exception {
		User ada = account("ada");
		String pledge = pledge();
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update().push("socialLinks",
				new SsoLink("apple", "https://appleid.apple.com", "pw-ada", Instant.now())), User.class);

		login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.linkRefused").value("alreadyLinked"));

		assertThat(mongo.getCollection("social_apple_tokens").countDocuments()).isOne();
		Thread.sleep(300);
		assertThat(CONNECT.requests("/social/apple/revoke")).isEmpty();
	}

	@Test
	void anExpiredPledgeLinksNothingAndLetsGoOfTheGrant() throws Exception {
		User ada = account("ada");
		String pledge = pledge();
		mongo.updateFirst(new Query(), Update.update("createdAt", Instant.now().minus(Duration.ofMinutes(11))),
				SocialLinkPledge.class);

		login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.linkRefused").value("expired"));

		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
		awaitRevocations(1);
		assertThat(CONNECT.requests("/social/apple/revoke")).singleElement()
				.satisfies(request -> assertThat(request.body()).contains("v1.sealed"));
	}

	@Test
	void theSweepLetsGoOfExpiredPledges() throws Exception {
		account("ada");
		pledge();
		pledges.sweep();
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isOne();

		mongo.updateFirst(new Query(), Update.update("createdAt", Instant.now().minus(Duration.ofMinutes(11))),
				SocialLinkPledge.class);
		pledges.sweep();

		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
		awaitRevocations(1);
		assertThat(CONNECT.requests("/social/apple/revoke")).hasSize(1);
	}

	@Test
	void anotherAccountsSignInSpendsThePledgeAndLinksNothing() throws Exception {
		User ada = account("ada");
		User bob = account("bob");
		String pledge = pledge();

		login("bob", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.linkRefused").value("expired"));
		login("ada", PASSWORD, pledge).andExpect(jsonPath("$.linkRefused").value("expired"));

		assertThat(reloaded(bob).hasSocialLink("apple")).isFalse();
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
	}

	@Test
	void aProviderSwitchedOffMeanwhileLinksNothing() throws Exception {
		User ada = account("ada");
		String pledge = pledge();
		ServerSettings stored = settings.get();
		stored.getApp().setSocialAppleEnabled(false);
		settings.save(stored);

		login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.linkRefused").value("notOffered"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
	}

	@Test
	void aSubjectTakenMeanwhileLinksNothing() throws Exception {
		User ada = account("ada");
		User bob = account("bob");
		String pledge = pledge();
		mongo.updateFirst(Query.query(Criteria.where("_id").is(bob.getId())), new Update().push("socialLinks",
				new SsoLink("apple", "https://appleid.apple.com", "pw-ada", Instant.now())), User.class);

		login("ada", PASSWORD, pledge).andExpect(status().isOk())
				.andExpect(jsonPath("$.linkRefused").value("linkedElsewhere"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
	}

	@Test
	void anSsoAccountIsOfferedNoPledge() throws Exception {
		User ada = account("ada");
		ada.setOrigin(User.Origin.OIDC);
		mongo.save(ada);

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoAccountNotLinked"))
				.andExpect(jsonPath("$.details.link").value("linkNotAllowed"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}

	@Test
	void aLocalAccountBoundToTheDirectoryIsOfferedNoPledge() throws Exception {
		User ada = account("ada");
		ada.setSsoLink(new SsoLink("ldap", "ldap://directory.example.org", "uid=ada", Instant.now()));
		mongo.save(ada);

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.link").value("linkNotAllowed"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}

	@Test
	void withLocalSignInOffNoPledgeIsOffered() throws Exception {
		account("ada");
		ServerSettings stored = settings.get();
		stored.getApp().setLocalAuthEnabled(false);
		settings.save(stored);

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.link").value("confirmationUnavailable"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}

	@Test
	void aSecondStepThatFollowedNoPasswordLinksNothing() throws Exception {
		User ada = account("ada");
		ada.setTotpEnabled(true);
		ada.setTotpSecret(totp.newSecret());
		ada.setTotpEnabledAt(Instant.now());
		List<String> codes = totp.newRecoveryCodes();
		ada.setRecoveryCodeHashes(new ArrayList<>(recoveryCodes.hashAll(codes)));
		mongo.save(ada);
		String pledge = pledge();
		// The challenge a sign-in with Apple or Google hands out: no password went before it.
		String mfaToken = tokens.issueMfaChallenge(ada, false);

		mvc.perform(post("/api/v1/auth/2fa").contentType(MediaType.APPLICATION_JSON)
				.content("{\"mfaToken\":\"" + mfaToken + "\",\"code\":\"" + codes.getFirst() + "\",\"linkPledge\":\""
						+ pledge + "\",\"linkVerifier\":\"" + VERIFIER + "\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.linkedProvider").doesNotExist())
				.andExpect(jsonPath("$.linkRefused").value("linkNotAllowed"));
		assertThat(reloaded(ada).hasSocialLink("apple")).isFalse();
		// Spent like any other refused pledge: recorded, its grant let go, and gone for a later
		// sign-in with the password.
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
		assertThat(audits(AuditAction.SOCIAL_REFUSED)).anySatisfy(entry -> assertThat(entry.getMetadata())
				.containsEntry("reason", "pledge.linkNotAllowed").containsEntry("provider", "apple"));
		awaitRevocations(1);
		assertThat(CONNECT.requests("/social/apple/revoke")).hasSize(1);
	}

	@Test
	void anAppleAddressAppleHasNotConfirmedIsRefusedAndOffersNothing() throws Exception {
		account("ada");
		CONNECT.answer("/social/verify", 200, PROFILE.replace("\"emailVerified\":true", "\"emailVerified\":false"));

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoEmailNotVerified"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}

	@Test
	void anAccountWithoutPasswordIsOfferedNoPledge() throws Exception {
		User ada = account("ada");
		ada.setPasswordHash(null);
		mongo.save(ada);

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.link").value("confirmationUnavailable"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
		awaitRevocations(1);
		assertThat(CONNECT.requests("/social/apple/revoke")).hasSize(1);
	}

	@Test
	void anAccountLinkedToAnotherAppleIdIsOfferedNothing() throws Exception {
		User ada = account("ada");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update().push("socialLinks",
				new SsoLink("apple", "https://appleid.apple.com", "other-subject", Instant.now())), User.class);

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoAccountNotLinked"))
				.andExpect(jsonPath("$.details.link").doesNotExist())
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}

	@Test
	void anAccountBoundToTheDirectoryIsNotEnteredThroughAnEarlierLink() throws Exception {
		User ada = account("ada");
		ada.setSsoLink(new SsoLink("ldap", "ldap://directory.example.org", "uid=ada", Instant.now()));
		mongo.save(ada);
		mongo.updateFirst(Query.query(Criteria.where("_id").is(ada.getId())), new Update().push("socialLinks",
				new SsoLink("apple", "https://appleid.apple.com", "pw-ada", Instant.now())), User.class);

		appleSignIn().andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("ssoAccountNotLinked"))
				.andExpect(jsonPath("$.details.linkPledge").doesNotExist());
		assertThat(mongo.getCollection("social_link_pledges").countDocuments()).isZero();
	}
}
