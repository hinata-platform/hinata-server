package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.HinataServerApplication;
import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.user.User;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The master key moves from {@code HINATA_DATA_SECRET} to OpenBao Transit and back, one
 * server start after the other on the same database, and every value stays readable.
 */
@Testcontainers(disabledWithoutDocker = true)
class KeyServiceSwitchIntegrationTest {

	private static final String ROOT = "root-token-for-tests-only";
	private static final String OPENBAO_ID = "openbao:transit/hinata";

	private static final MongoDBContainer MONGO = TestMongo.container();
	private static final GenericContainer<?> OPENBAO = new GenericContainer<>("quay.io/openbao/openbao:2.7.3")
			.withEnv("BAO_DEV_ROOT_TOKEN_ID", ROOT)
			.withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
			.withExposedPorts(8200)
			.waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200));

	@TempDir
	static Path dir;

	@BeforeAll
	static void start() throws Exception {
		MONGO.start();
		OPENBAO.start();
		openBao("sys/mounts/transit", "{\"type\":\"transit\"}");
		openBao("transit/keys/hinata", "{\"type\":\"aes256-gcm96\"}");
	}

	@AfterAll
	static void stop() {
		OPENBAO.stop();
		MONGO.stop();
	}

	@Test
	void switchingFromTheLocalKeyToOpenBao_andBack_keepsEveryValueReadable() throws Exception {
		Path token = Files.writeString(dir.resolve("openbao-token"), ROOT);
		String[] openBao = {"--hinata.kms.address=http://127.0.0.1:" + OPENBAO.getMappedPort(8200),
				"--hinata.kms.auth=token", "--hinata.kms.token-file=" + token};

		try (var app = run()) {
			app.getBean(MongoTemplate.class).save(User.builder().id("u1").username("ada").email("ada@example.org")
					.displayName("Ada").totpSecret("TOTPSECRETBASE32").build());
		}
		assertThat(masterKeysOfDataKeys()).containsOnlyKeys(HinataMasterKey.ID);

		try (var app = run(with(openBao, "--hinata.kms.provider=openbao"))) {
			assertThat(totpOf(app)).isEqualTo("TOTPSECRETBASE32");
		}
		assertThat(masterKeysOfDataKeys()).containsOnlyKeys(OPENBAO_ID);

		try (var app = run(with(openBao, "--hinata.kms.provider=openbao", "--hinata.data-secret="))) {
			assertThat(totpOf(app)).isEqualTo("TOTPSECRETBASE32");
		}

		try (var app = run(with(openBao, "--hinata.kms.provider=local"))) {
			assertThat(totpOf(app)).isEqualTo("TOTPSECRETBASE32");
		}
		assertThat(masterKeysOfDataKeys()).containsOnlyKeys(HinataMasterKey.ID);

		try (var app = run()) {
			assertThat(totpOf(app)).isEqualTo("TOTPSECRETBASE32");
		}
	}

	private static ConfigurableApplicationContext run(String... args) {
		List<String> all = new ArrayList<>(List.of("--spring.mongodb.uri=" + MONGO.getReplicaSetUrl("hinata"),
				"--server.port=0", "--hinata.mongodb.tls.enabled=false", "--hinata.gateway.enabled=false",
				"--hinata.demo.seed=false", "--management.health.mail.enabled=false"));
		all.addAll(List.of(args));
		SpringApplication application = new SpringApplicationBuilder(HinataServerApplication.class).build();
		return application.run(all.toArray(String[]::new));
	}

	private static String[] with(String[] base, String... more) {
		List<String> all = new ArrayList<>(List.of(base));
		all.addAll(List.of(more));
		return all.toArray(String[]::new);
	}

	private static String totpOf(ConfigurableApplicationContext app) {
		return app.getBean(MongoTemplate.class).findById("u1", User.class).getTotpSecret();
	}

	private static Map<String, Long> masterKeysOfDataKeys() {
		try (var client = MongoClients.create(MONGO.getReplicaSetUrl("hinata"))) {
			return client.getDatabase("hinata").getCollection("openfle_keys").find()
					.into(new ArrayList<Document>()).stream()
					.collect(Collectors.groupingBy(doc -> doc.getString("masterKeyId"), TreeMap::new,
							Collectors.counting()));
		}
	}

	private static void openBao(String path, String json) throws Exception {
		HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
						URI.create("http://127.0.0.1:" + OPENBAO.getMappedPort(8200) + "/v1/" + path))
				.header("X-Vault-Token", ROOT)
				.POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).isLessThan(300);
	}
}
