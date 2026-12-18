package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.auth.TokenService;
import com.ahmadre.hinata.me.RecoveryCodeService;
import com.ahmadre.hinata.me.RefreshSession;
import com.ahmadre.hinata.me.TotpService;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.SsoLink;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.jayway.jsonpath.JsonPath;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Changing the sign-in address asks for what the account already has, as linking Apple or Google
 * does: a session alone must not be enough to move the account, and with it every later password
 * reset, to another inbox.
 */
class EmailChangeConfirmationIntegrationTest extends SocialIntegrationSupport {

	private static final String PASSWORD = "correct horse battery";
	private static final String NEW_ADDRESS = "ada.new@example.org";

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

	/** What the app that starts a browser sign-in keeps to itself. */
	private static final String VERIFIER = "the-verifier-only-the-starting-app-holds-0123456789";

	@BeforeEach
	void clean() {
		for (String collection : List.of("server_settings", "audit_log", "users", "sessions",
				"social_link_attempts", "notifications", "login_attempts", "social_nonces", "social_apple_tokens",
				"social_link_codes")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setSocialAppleEnabled(true);
		settings.save(stored);
		CONNECT.answer("/social/apple/revoke", 204, "");
	}

	/** Connect checks the next Apple token into [subject], with a grant. */
	private static String appleProfile(String subject) {
		return """
				{"provider":"apple","issuer":"https://appleid.apple.com","subject":"%s",
				"email":"x7k2@privaterelay.appleid.com","emailVerified":true,"privateRelay":true,"name":null,
				"hostedDomain":null,"appleRefreshToken":"v1.sealed-%s","appleClientId":"com.ahmadre.hinata"}""".formatted(subject, subject);
	}

	/** An account Apple made, behind a relay address, with neither password nor authenticator. */
	private User madeByApple(String username) {
		User user = user(username);
		user.setEmail(username + "@privaterelay.appleid.com");
		user.setSocialLinks(new ArrayList<>(List.of(
				new SsoLink("apple", "https://appleid.apple.com", "apple-" + username, Instant.now()))));
		return mongo.save(user);
	}

	private String nonce() throws Exception {
		String body = mvc.perform(post("/api/v1/auth/social/apple/nonce")).andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.nonce");
	}

	private static String appleSheet(String nonce) {
		return "\"social\":{\"provider\":\"apple\",\"idToken\":\"id.token.value\",\"authorizationCode\":\"code-1\","
				+ "\"nonce\":\"" + nonce + "\"}";
	}

	private static String browserCode(String code, String verifier) {
		return "\"social\":{\"code\":\"" + code + "\",\"verifier\":\"" + verifier + "\"}";
	}

	private long grants() {
		return mongo.getCollection("social_apple_tokens").countDocuments();
	}

	private User withPassword(String username) {
		User user = user(username);
		user.setPasswordHash(passwordEncoder.encode(PASSWORD));
		return mongo.save(user);
	}

	private List<String> withAuthenticator(User user, Instant enabledAt) {
		user.setTotpEnabled(true);
		user.setTotpSecret(totp.newSecret());
		user.setTotpEnabledAt(enabledAt);
		List<String> codes = totp.newRecoveryCodes();
		user.setRecoveryCodeHashes(new ArrayList<>(recoveryCodes.hashAll(codes)));
		mongo.save(user);
		return codes;
	}

	private String bearer(User user) {
		return "Bearer " + tokens.issue(user).accessToken();
	}

	private String bearerSince(User user, Instant began) {
		RefreshSession session = mongo.save(RefreshSession.builder().userId(user.getId()).createdAt(began)
				.lastActiveAt(began).expiresAt(began.plus(Duration.ofDays(30))).build());
		return "Bearer " + tokens.issue(user, session.getId()).accessToken();
	}

	private ResultActions change(String authorization, String address, String confirmation) throws Exception {
		String body = "{\"newEmail\":\"" + address + "\"" + (confirmation.isEmpty() ? "" : "," + confirmation) + "}";
		return mvc.perform(post("/api/v1/me/email-change").header("Authorization", authorization)
				.contentType(MediaType.APPLICATION_JSON).content(body));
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

	@Test
	void thePasswordConfirmsTheChange() throws Exception {
		User ada = withPassword("ada");

		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isAccepted());

		assertThat(reloaded(ada).getPendingEmail()).isEqualTo(NEW_ADDRESS);
		assertThat(audits(AuditAction.EMAIL_CHANGE_REQUESTED)).hasSize(1);
	}

	@Test
	void aWrongPasswordChangesNothing() throws Exception {
		User ada = withPassword("ada");

		change(bearer(ada), NEW_ADDRESS, password("wrong")).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationFailed"));

		assertThat(reloaded(ada).getPendingEmail()).isNull();
		assertThat(reloaded(ada).getEmailChangeTokenHash()).isNull();
		assertThat(audits(AuditAction.EMAIL_CHANGE_REFUSED)).hasSize(1);
		assertThat(audits(AuditAction.EMAIL_CHANGE_REQUESTED)).isEmpty();
	}

	@Test
	void withoutAConfirmationTheServerNamesWhatItTakes() throws Exception {
		User ada = withPassword("ada");

		change(bearer(ada), NEW_ADDRESS, "").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationRequired"))
				.andExpect(jsonPath("$.details.methods").value("password"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void withoutAPasswordAnEarlierAuthenticatorConfirmsTheChange() throws Exception {
		User ada = user("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		String since = bearerSince(ada, Instant.now().minus(Duration.ofHours(1)));

		change(since, NEW_ADDRESS, "").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.methods").value("totp"));
		change(since, NEW_ADDRESS, "\"totpCode\":\"" + codes.getFirst() + "\"").andExpect(status().isAccepted());

		assertThat(reloaded(ada).getPendingEmail()).isEqualTo(NEW_ADDRESS);
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size() - 1);
	}

	@Test
	void anAuthenticatorSetUpInThisSessionConfirmsNothing() throws Exception {
		User ada = user("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofMinutes(5)));
		String code = "\"totpCode\":\"" + codes.getFirst() + "\"";

		change(bearerSince(ada, Instant.now().minus(Duration.ofHours(1))), NEW_ADDRESS, code)
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
		// A token without a session cannot say when it began.
		change(bearer(ada), NEW_ADDRESS, code).andExpect(status().isConflict());
		assertThat(reloaded(ada).getPendingEmail()).isNull();
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size());
	}

	@Test
	void anAccountWithNeitherCannotChangeItsAddressYet() throws Exception {
		User ada = mongo.save(user("ada"));

		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void tooManyWrongPasswordsStopTheGuessing() throws Exception {
		User ada = withPassword("ada");

		int refused = 0;
		while (refused < 20) {
			int status = change(bearer(ada), NEW_ADDRESS, password("wrong")).andReturn().getResponse().getStatus();
			if (status == 429) {
				break;
			}
			assertThat(status).isEqualTo(403);
			refused++;
		}
		assertThat(refused).isBetween(1, 19);
		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isTooManyRequests());
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void whetherAnAddressIsTakenShowsOnlyAfterTheConfirmation() throws Exception {
		User ada = withPassword("ada");
		User bea = user("bea");
		bea.setEmail("bea@example.org");
		mongo.save(bea);

		change(bearer(ada), "bea@example.org", password("wrong")).andExpect(status().isForbidden());
		change(bearer(ada), "bea@example.org", password(PASSWORD)).andExpect(status().isConflict());
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void theCurrentAddressIsRefusedBeforeAnythingIsAsked() throws Exception {
		User ada = withPassword("ada");

		change(bearer(ada), "ADA@example.org", "").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").doesNotExist());
		assertThat(audits(AuditAction.EMAIL_CHANGE_REFUSED)).isEmpty();
	}

	@Test
	void anAccountWithAPasswordConfirmsWithItOnly() throws Exception {
		User ada = withPassword("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));

		change(bearerSince(ada, Instant.now()), NEW_ADDRESS, "\"totpCode\":\"" + codes.getFirst() + "\"")
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.methods").value("password"));
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size());
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void aWrongCodeChangesNothing() throws Exception {
		User ada = user("ada");
		withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));

		change(bearerSince(ada, Instant.now().minus(Duration.ofHours(1))), NEW_ADDRESS, "\"totpCode\":\"000000\"")
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationFailed"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void guessingThePasswordElsewhereCountsTowardsTheSameLock() throws Exception {
		User ada = withPassword("ada");
		String body = "{\"currentPassword\":\"wrong\",\"newPassword\":\"another long password 42\"}";

		int refused = 0;
		while (refused < 20) {
			int status = mvc.perform(post("/api/v1/auth/password").header("Authorization", bearer(ada))
					.contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus();
			if (status == 429) {
				break;
			}
			assertThat(status).isEqualTo(400);
			refused++;
		}
		assertThat(refused).isBetween(1, 19);
		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isTooManyRequests());
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void guessingTheCodeAtSignInLocksOnlyTheSignIn_andOldChallengesEnd() throws Exception {
		User ada = withPassword("ada");
		withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		String challenge = tokens.issueMfaChallenge(ada, true);
		String body = "{\"mfaToken\":\"" + challenge + "\",\"code\":\"000000\"}";

		int refused = guessUntilLocked(() -> mvc.perform(post("/api/v1/auth/2fa")
				.contentType(MediaType.APPLICATION_JSON).content(body)), 401);
		assertThat(refused).isBetween(1, 19);
		assertThat(audits(AuditAction.LOGIN_BLOCKED)).isNotEmpty();
		// The session's own confirmations are another door.
		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isAccepted());

		// A challenge from before the password changed does not complete.
		mongo.getCollection("social_link_attempts").deleteMany(new Document());
		User changed = reloaded(ada);
		changed.setPasswordChangedAt(Instant.now().plusSeconds(5));
		mongo.save(changed);
		mvc.perform(post("/api/v1/auth/2fa").contentType(MediaType.APPLICATION_JSON).content(body))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.details.code").doesNotExist());
		assertThat(mongo.getCollection("social_link_attempts").countDocuments()).isZero();
	}

	@Test
	void triesWhileLockedDoNotExtendTheLock_andItEndsOnTime() throws Exception {
		User ada = withPassword("ada");
		guessUntilLocked(() -> change(bearer(ada), NEW_ADDRESS, password("wrong")), 403);
		for (int i = 0; i < 10; i++) {
			change(bearer(ada), NEW_ADDRESS, password("wrong")).andExpect(status().isTooManyRequests());
		}

		mongo.getCollection("social_link_attempts").updateMany(new Document(),
				new Document("$set", new Document("blockedUntil", java.util.Date.from(Instant.now().minusSeconds(1)))));

		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isAccepted());
	}

	@Test
	void guessingTheCodeToTurnTwoFactorOffIsCounted() throws Exception {
		User ada = user("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		String wrong = "{\"code\":\"000000\"}";

		int refused = guessUntilLocked(() -> mvc.perform(post("/api/v1/me/2fa/disable")
				.header("Authorization", bearer(ada)).contentType(MediaType.APPLICATION_JSON).content(wrong)), 400);
		assertThat(refused).isBetween(1, 19);
		mvc.perform(post("/api/v1/me/2fa/recovery-codes/regenerate").header("Authorization", bearer(ada))
				.contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + codes.getFirst() + "\"}"))
				.andExpect(status().isTooManyRequests());
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size());
	}

	@Test
	void aRightPasswordDoesNotClearWrongCodes() throws Exception {
		String wrong = "{\"code\":\"000000\"}";
		User bea = withPassword("bea");
		withAuthenticator(bea, Instant.now().minus(Duration.ofDays(1)));
		int budget = guessUntilLocked(() -> mvc.perform(post("/api/v1/me/2fa/disable")
				.header("Authorization", bearer(bea)).contentType(MediaType.APPLICATION_JSON).content(wrong)), 400);

		User ada = withPassword("ada");
		withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		mvc.perform(post("/api/v1/me/2fa/disable").header("Authorization", bearer(ada))
				.contentType(MediaType.APPLICATION_JSON).content(wrong)).andExpect(status().isBadRequest());
		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isAccepted());
		int left = guessUntilLocked(() -> mvc.perform(post("/api/v1/me/2fa/disable")
				.header("Authorization", bearer(ada)).contentType(MediaType.APPLICATION_JSON).content(wrong)), 400);

		assertThat(left).isEqualTo(budget - 1);
	}

	@Test
	void aRecoveryCodeWithoutItsDashConfirms_once() throws Exception {
		User ada = user("ada");
		List<String> codes = withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		String typed = codes.getFirst().replace("-", "").toLowerCase(java.util.Locale.ROOT);
		String since = bearerSince(ada, Instant.now().minus(Duration.ofHours(1)));

		change(since, NEW_ADDRESS, "\"totpCode\":\"" + typed + "\"").andExpect(status().isAccepted());
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size() - 1);
		change(since, "other@example.org", "\"totpCode\":\"" + typed + "\"").andExpect(status().isForbidden());
	}

	@Test
	void changingThePasswordEndsAWaitingSignIn() throws Exception {
		User ada = withPassword("ada");
		mvc.perform(post("/api/v1/auth/password").header("Authorization", bearer(ada))
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"another long password 42\"}"))
				.andExpect(status().is2xxSuccessful());

		assertThat(reloaded(ada).getPasswordChangedAt()).isNotNull();
	}

	private interface Request {
		ResultActions send() throws Exception;
	}

	/** Sends [request] until it is refused with 429; returns how many [expected] refusals came first. */
	private static int guessUntilLocked(Request request, int expected) throws Exception {
		int refused = 0;
		while (refused < 20) {
			int status = request.send().andReturn().getResponse().getStatus();
			if (status == 429) {
				return refused;
			}
			assertThat(status).isEqualTo(expected);
			refused++;
		}
		return refused;
	}

	@Test
	void anAdministratorChangesTheOwnAddressInTheAccount() throws Exception {
		User admin = withPassword("root");
		admin.getRoles().add(Role.ADMIN);
		mongo.save(admin);
		User bea = user("bea");

		mvc.perform(patch("/api/v1/admin/users/" + admin.getId()).header("Authorization", bearer(admin))
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + NEW_ADDRESS + "\"}"))
				.andExpect(status().isBadRequest());
		assertThat(reloaded(admin).getEmail()).isEqualTo("root@example.org");
		mvc.perform(patch("/api/v1/admin/users/" + bea.getId()).header("Authorization", bearer(admin))
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"bea.new@example.org\"}"))
				.andExpect(status().isOk());
		assertThat(reloaded(bea).getEmail()).isEqualTo("bea.new@example.org");
	}

	// --- A fresh sign-in with Apple or Google (HP-77) ------------------------

	@Test
	void withNeitherTheServerAsksForASignInWithTheLinkedProvider() throws Exception {
		User ada = madeByApple("ada");

		change(bearer(ada), NEW_ADDRESS, "").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationRequired"))
				.andExpect(jsonPath("$.details.methods").value("social"))
				.andExpect(jsonPath("$.details.providers").value("apple"));
	}

	private void localSignInOff() {
		ServerSettings stored = settings.get();
		stored.getApp().setLocalAuthEnabled(false);
		settings.save(stored);
	}

	@Test
	void withLocalSignInOffThePasswordConfirmsNoChange() throws Exception {
		User ada = withPassword("ada");
		localSignInOff();

		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void withLocalSignInOffTheLinkedProviderConfirmsInsteadOfThePassword() throws Exception {
		User ada = madeByApple("ada");
		ada.setPasswordHash(passwordEncoder.encode(PASSWORD));
		mongo.save(ada);
		localSignInOff();

		change(bearer(ada), NEW_ADDRESS, password(PASSWORD)).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationRequired"))
				.andExpect(jsonPath("$.details.methods").value("social"))
				.andExpect(jsonPath("$.details.providers").value("apple"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void aFreshAppleSignInConfirmsTheChange_andItsGrantIsKept() throws Exception {
		User ada = madeByApple("ada");
		CONNECT.answer("/social/verify", 200, appleProfile("apple-ada"));

		change(bearer(ada), NEW_ADDRESS, appleSheet(nonce())).andExpect(status().isAccepted());

		assertThat(reloaded(ada).getPendingEmail()).isEqualTo(NEW_ADDRESS);
		assertThat(audits(AuditAction.EMAIL_CHANGE_REQUESTED)).hasSize(1);
		assertThat(grants()).isEqualTo(1);
	}

	@Test
	void aBrowserCodeWithAnotherVerifierConfirmsNothing() throws Exception {
		User ada = madeByApple("ada");
		String code = linkCodes.issue(new com.ahmadre.hinata.auth.social.SocialProfile("apple",
				"https://appleid.apple.com", "apple-ada", null, true, true, null, null, "v1.sealed", "com.ahmadre.hinata"),
				challengeOf(VERIFIER));

		change(bearer(ada), NEW_ADDRESS, browserCode(code, "another-verifier-the-starting-app-never-held-0123"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.linkCodeInvalid"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void aBrowserCodeWithItsVerifierConfirmsTheChange() throws Exception {
		User ada = madeByApple("ada");
		String code = linkCodes.issue(new com.ahmadre.hinata.auth.social.SocialProfile("apple",
				"https://appleid.apple.com", "apple-ada", null, true, true, null, null, "v1.sealed", "com.ahmadre.hinata"),
				challengeOf(VERIFIER));

		change(bearer(ada), NEW_ADDRESS, browserCode(code, VERIFIER)).andExpect(status().isAccepted());

		assertThat(reloaded(ada).getPendingEmail()).isEqualTo(NEW_ADDRESS);
	}

	@Test
	void anotherAppleIdConfirmsNothing_andCountsAsWrong() throws Exception {
		User ada = madeByApple("ada");
		CONNECT.answer("/social/verify", 200, appleProfile("someone-else"));

		change(bearer(ada), NEW_ADDRESS, appleSheet(nonce())).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.me.socialConfirmationFailed"));

		assertThat(reloaded(ada).getPendingEmail()).isNull();
		assertThat(audits(AuditAction.EMAIL_CHANGE_REFUSED)).hasSize(1);
		assertThat(mongo.getCollection("social_link_attempts").countDocuments()).isPositive();
		assertThat(grants()).isZero();
	}

	@Test
	void aNonceConfirmsOnce() throws Exception {
		User ada = madeByApple("ada");
		CONNECT.answer("/social/verify", 200, appleProfile("apple-ada"));
		String nonce = nonce();

		change(bearer(ada), NEW_ADDRESS, appleSheet(nonce)).andExpect(status().isAccepted());
		change(bearer(ada), "ada.other@example.org", appleSheet(nonce)).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.social.invalidNonce"));
		assertThat(reloaded(ada).getPendingEmail()).isEqualTo(NEW_ADDRESS);
	}

	@Test
	void anAuthenticatorSetUpInThisSessionLeavesNoWayToConfirm() throws Exception {
		User ada = madeByApple("ada");
		Instant began = Instant.now().minus(Duration.ofHours(1));
		String code = withAuthenticator(ada, Instant.now()).getFirst();
		CONNECT.answer("/social/verify", 200, appleProfile("apple-ada"));

		// Neither the code from the session's own authenticator nor Apple stands in for the second
		// factor the account now has.
		change(bearerSince(ada, began), NEW_ADDRESS, "\"totpCode\":\"" + code + "\"," + appleSheet(nonce()))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void anAccountWithAnEarlierAuthenticatorConfirmsWithItsCodeOnly() throws Exception {
		User ada = madeByApple("ada");
		withAuthenticator(ada, Instant.now().minus(Duration.ofDays(1)));
		CONNECT.answer("/social/verify", 200, appleProfile("apple-ada"));
		String since = bearerSince(ada, Instant.now().minus(Duration.ofHours(1)));

		change(since, NEW_ADDRESS, appleSheet(nonce())).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.methods").value("totp"));
		change(since, NEW_ADDRESS, "\"totpCode\":\"000000\"," + appleSheet(nonce()))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationFailed"));
		// A token that names no session cannot date the authenticator, and Apple does not stand in.
		change(bearer(ada), NEW_ADDRESS, appleSheet(nonce())).andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void anAccountTheDirectoryDecidesAboutIsNotConfirmedByASignIn() throws Exception {
		User ada = madeByApple("ada");
		ada.setSsoLink(new SsoLink("oidc", "https://idp.example.org", "ada-in-the-directory", Instant.now()));
		mongo.save(ada);

		change(bearer(ada), NEW_ADDRESS, "").andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
	}

	@Test
	void anAccountWithAPasswordCannotConfirmWithASignIn() throws Exception {
		User ada = withPassword("ada");
		ada.setSocialLinks(new ArrayList<>(List.of(
				new SsoLink("apple", "https://appleid.apple.com", "apple-ada", Instant.now()))));
		mongo.save(ada);
		CONNECT.answer("/social/verify", 200, appleProfile("apple-ada"));

		change(bearer(ada), NEW_ADDRESS, appleSheet(nonce())).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.methods").value("password"));
		assertThat(reloaded(ada).getPendingEmail()).isNull();
	}

	@Test
	void aProviderSwitchedOffNoLongerConfirms() throws Exception {
		User ada = madeByApple("ada");
		ServerSettings stored = settings.get();
		stored.getApp().setSocialAppleEnabled(false);
		settings.save(stored);

		change(bearer(ada), NEW_ADDRESS, "").andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.me.confirmationUnavailable"));
	}

	@Test
	void linkingAnotherProviderStillTakesAPassword() throws Exception {
		User ada = madeByApple("ada");

		mvc.perform(post("/api/v1/me/social/link/complete").header("Authorization", bearer(ada))
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"code\":\"any-code\",\"verifier\":\"" + VERIFIER + "\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.details.code").value("error.social.confirmationUnavailable"));
	}
}
