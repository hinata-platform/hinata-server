package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.auth.TokenService;
import com.ahmadre.hinata.me.RecoveryCodeService;
import com.ahmadre.hinata.me.RefreshSession;
import com.ahmadre.hinata.me.TotpService;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HP-69: a reset link proves the mailbox, not the second factor. For an account with an
 * authenticator the code comes with the new password, and nothing changes until it holds.
 */
class PasswordResetTwoFactorIntegrationTest extends SocialIntegrationSupport {

	private static final String OLD = "the old long password";
	private static final String NEW = "a brand new long password";

	@Autowired
	private TokenService tokens;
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

	@BeforeEach
	void clean() {
		for (String collection : List.of("server_settings", "audit_log", "users", "sessions",
				"social_link_attempts", "notifications")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		settings.save(stored);
	}

	/** [username] with a password, a pending reset link and one session; the link's token. */
	private String withLink(User user) {
		user.setPasswordHash(passwordEncoder.encode(OLD));
		user.setEmailVerified(true);
		user.setPasswordResetTokenHash(passwordEncoder.encode("secret"));
		user.setPasswordResetExpiresAt(Instant.now().plus(Duration.ofMinutes(10)));
		mongo.save(user);
		Instant began = Instant.now().minus(Duration.ofHours(1));
		mongo.save(RefreshSession.builder().userId(user.getId()).createdAt(began).lastActiveAt(began)
				.expiresAt(began.plus(Duration.ofDays(30))).build());
		return user.getId() + ".secret";
	}

	private List<String> withAuthenticator(User user) {
		user.setTotpEnabled(true);
		user.setTotpSecret(totp.newSecret());
		user.setTotpEnabledAt(Instant.now().minus(Duration.ofDays(1)));
		List<String> codes = totp.newRecoveryCodes();
		user.setRecoveryCodeHashes(new ArrayList<>(recoveryCodes.hashAll(codes)));
		mongo.save(user);
		return codes;
	}

	private ResultActions accept(String token, String code) throws Exception {
		String body = "{\"token\":\"" + token + "\",\"password\":\"" + NEW + "\""
				+ (code == null ? "" : ",\"code\":\"" + code + "\"") + "}";
		return mvc.perform(post("/api/v1/auth/reset/accept").contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private User reloaded(User user) {
		return users.findById(user.getId()).orElseThrow();
	}

	private long sessionsOf(User user) {
		return mongo.count(Query.query(Criteria.where("userId").is(user.getId())), RefreshSession.class);
	}

	private List<AuditLog> audits(AuditAction action) {
		return mongo.find(Query.query(Criteria.where("action").is(action)), AuditLog.class);
	}

	@Test
	void withoutAnAuthenticatorTheLinkSignsInAsBefore() throws Exception {
		User ada = user("ada");
		String token = withLink(ada);

		accept(token, null).andExpect(status().isOk())
				.andExpect(jsonPath("$.mfaRequired").value(false))
				.andExpect(jsonPath("$.accessToken").isNotEmpty());

		assertThat(passwordEncoder.matches(NEW, reloaded(ada).getPasswordHash())).isTrue();
		assertThat(reloaded(ada).getPasswordResetTokenHash()).isNull();
		// The old session ended; the one just opened remains.
		assertThat(sessionsOf(ada)).isEqualTo(1);
		assertThat(audits(AuditAction.PASSWORD_RESET_COMPLETED)).hasSize(1);
		// The link is spent.
		accept(token, null).andExpect(status().isBadRequest());
	}

	@Test
	void withAnAuthenticatorTheMailboxAloneChangesNothing() throws Exception {
		User ada = user("ada");
		String token = withLink(ada);
		withAuthenticator(ada);

		accept(token, null).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.details.code").value("error.me.passwordResetCodeRequired"));
		accept(token, "000000").andExpect(status().isForbidden())
				.andExpect(jsonPath("$.details.code").value("error.me.passwordResetCodeInvalid"));

		assertThat(passwordEncoder.matches(OLD, reloaded(ada).getPasswordHash())).isTrue();
		assertThat(reloaded(ada).getPasswordResetTokenHash()).isNotNull();
		assertThat(sessionsOf(ada)).isEqualTo(1);
		assertThat(audits(AuditAction.PASSWORD_RESET_COMPLETED)).isEmpty();
		assertThat(audits(AuditAction.MFA_FAILURE)).hasSize(1);
	}

	@Test
	void withItsCodeTheLinkSignsIn() throws Exception {
		User ada = user("ada");
		String token = withLink(ada);
		List<String> codes = withAuthenticator(ada);

		accept(token, codes.getFirst()).andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty());

		assertThat(passwordEncoder.matches(NEW, reloaded(ada).getPasswordHash())).isTrue();
		assertThat(reloaded(ada).getRecoveryCodeHashes()).hasSize(codes.size() - 1);
		assertThat(sessionsOf(ada)).isEqualTo(1);
	}

	@Test
	void tooManyWrongCodesStopTheGuessing() throws Exception {
		User ada = user("ada");
		String token = withLink(ada);
		List<String> codes = withAuthenticator(ada);

		int refused = 0;
		while (refused < 20) {
			int status = accept(token, "000000").andReturn().getResponse().getStatus();
			if (status == 429) {
				break;
			}
			assertThat(status).isEqualTo(403);
			refused++;
		}
		assertThat(refused).isBetween(1, 19);
		accept(token, codes.getFirst()).andExpect(status().isTooManyRequests());
		assertThat(passwordEncoder.matches(OLD, reloaded(ada).getPasswordHash())).isTrue();

		// Guessing with the mailbox locks the reset only: the owner still signs in.
		String challenge = tokens.issueMfaChallenge(reloaded(ada), true);
		mvc.perform(post("/api/v1/auth/2fa").contentType(MediaType.APPLICATION_JSON)
						.content("{\"mfaToken\":\"" + challenge + "\",\"code\":\"" + codes.get(1) + "\"}"))
				.andExpect(status().isOk());
	}

	@Test
	void theWebFormSendsAnAccountWithAnAuthenticatorToTheApp() throws Exception {
		User ada = user("ada");
		String token = withLink(ada);
		withAuthenticator(ada);

		mvc.perform(post("/api/v1/me/password-reset/confirm").header("Accept-Language", "en")
						.contentType(MediaType.APPLICATION_FORM_URLENCODED)
						.param("token", token).param("password", NEW))
				.andExpect(status().isOk())
				.andExpect(content().string(org.hamcrest.Matchers.containsString("Open the link in the app")));
		assertThat(passwordEncoder.matches(OLD, reloaded(ada).getPasswordHash())).isTrue();
	}
}
