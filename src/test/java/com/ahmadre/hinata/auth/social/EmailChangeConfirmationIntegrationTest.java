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
}
