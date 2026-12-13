package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A password stored as a BCrypt hash signs in as before and is stored as Argon2id afterwards; a
 * wrong password changes nothing. Over real HTTP, through the sign-in endpoint.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class PasswordHashUpgradeIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	private static final String PASSWORD = "Umstellung-Test-2026!";

	@Autowired
	private UserRepository users;
	@Autowired
	private MongoTemplate mongo;
	@Autowired
	private PasswordEncoder passwords;
	@Autowired
	private PasswordHashUpgrade upgrade;

	@LocalServerPort
	private int port;

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

	@BeforeEach
	void clean() {
		for (String collection : List.of("users", "sessions", "login_attempts")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
	}

	@Test
	void login_withABcryptHash_signsIn_andStoresArgon2idAfterwards() throws Exception {
		User user = account("mara", new BCryptPasswordEncoder(4).encode(PASSWORD));

		assertThat(login("mara", PASSWORD)).isEqualTo(200);

		String stored = storedHash(user);
		assertThat(stored).startsWith("{argon2}$argon2id$v=19$m=65536,t=3,p=4$");
		assertThat(passwords.matches(PASSWORD, stored)).isTrue();
		assertThat(login("mara", PASSWORD)).as("again, with the new hash").isEqualTo(200);
		assertThat(storedHash(user)).as("an Argon2id hash is not replaced again").isEqualTo(stored);
	}

	@Test
	void login_withAWrongPassword_isRefused_andLeavesTheHashAlone() throws Exception {
		String legacy = new BCryptPasswordEncoder(4).encode(PASSWORD);
		User old = account("lena", legacy);
		String current = passwords.encode(PASSWORD);
		User fresh = account("tom", current);

		assertThat(login("lena", "falsch")).isEqualTo(401);
		assertThat(login("tom", "falsch")).isEqualTo(401);

		assertThat(storedHash(old)).isEqualTo(legacy);
		assertThat(storedHash(fresh)).isEqualTo(current);
	}

	@Test
	void login_withANewAccount_storesArgon2idFromTheStart() throws Exception {
		User user = account("ida", passwords.encode(PASSWORD));

		assertThat(storedHash(user)).startsWith("{argon2}");
		assertThat(login("ida", PASSWORD)).isEqualTo(200);
	}

	@Test
	void upgrade_afterThePasswordChangedMeanwhile_keepsTheNewPassword() {
		String legacy = new BCryptPasswordEncoder(4).encode(PASSWORD);
		User signingIn = account("finn", legacy);
		String changedElsewhere = passwords.encode("Ganz-neues-Passwort-2026");
		mongo.getCollection("users").updateOne(new Document("_id", new org.bson.types.ObjectId(signingIn.getId())),
				new Document("$set", new Document("passwordHash", changedElsewhere)));

		boolean replaced = upgrade.upgrade(signingIn, PASSWORD);

		assertThat(replaced).isFalse();
		assertThat(storedHash(signingIn)).isEqualTo(changedElsewhere);
		assertThat(signingIn.getPasswordHash()).as("the loaded account keeps the hash it had").isEqualTo(legacy);
	}

	private User account(String name, String hash) {
		return users.save(User.builder().email(name + "@example.org").username(name).displayName(name)
				.passwordHash(hash).roles(Set.of(Role.MEMBER)).active(true).build());
	}

	private String storedHash(User user) {
		return users.findById(user.getId()).orElseThrow().getPasswordHash();
	}

	private int login(String identifier, String password) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(
						"{\"identifier\":\"" + identifier + "\",\"password\":\"" + password + "\"}"))
				.build();
		return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
	}
}
