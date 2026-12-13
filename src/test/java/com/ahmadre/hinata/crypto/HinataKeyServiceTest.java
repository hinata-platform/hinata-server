package com.ahmadre.hinata.crypto;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * How the hinata settings for the master key turn into OpenFLE settings: the local key
 * from {@code HINATA_DATA_SECRET}, OpenBao Transit, or both while moving from one to the
 * other.
 */
class HinataKeyServiceTest {

	private static final String SECRET = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
	private static final String ADDRESS = "https://openbao.internal:8200";

	@Test
	void local_withDataSecret_setsTheDerivedMasterKey_andNoOpenBao() {
		MockEnvironment env = process(new MockEnvironment().withProperty("hinata.data-secret", SECRET));

		assertThat(env.getProperty("openfle.master-keys[0].id")).isEqualTo(HinataMasterKey.ID);
		assertThat(env.getProperty("openfle.master-keys[0].value"))
				.isEqualTo(Base64.getEncoder().encodeToString(HinataMasterKey.derive(SECRET)));
		assertThat(env.containsProperty("openfle.openbao.address")).isFalse();
		assertThat(env.containsProperty("openfle.active-master-key")).isFalse();
	}

	@Test
	void local_withoutDataSecret_refusesToStart_namingBothWays() {
		assertThatThrownBy(() -> process(new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_DATA_SECRET")
				.hasMessageContaining("HINATA_KMS_PROVIDER=openbao");
	}

	@Test
	void local_withAShortSecret_refusesToStart_withoutQuotingIt() {
		String shortSecret = Base64.getEncoder().encodeToString(new byte[16]);

		assertThatThrownBy(() -> process(new MockEnvironment().withProperty("hinata.data-secret", shortSecret)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("16 bytes")
				.hasMessageNotContaining(shortSecret);
	}

	@Test
	void openBao_withoutDataSecret_setsOnlyOpenBao_withKubernetesDefaults() {
		MockEnvironment env = process(openBao());

		assertThat(env.getProperty("openfle.openbao.address")).isEqualTo(ADDRESS);
		assertThat(env.getProperty("openfle.openbao.mount")).isEqualTo("transit");
		assertThat(env.getProperty("openfle.openbao.key")).isEqualTo("hinata");
		assertThat(env.getProperty("openfle.openbao.auth.method")).isEqualTo("kubernetes");
		assertThat(env.getProperty("openfle.openbao.auth.role")).isEqualTo("hinata-server");
		assertThat(env.containsProperty("openfle.openbao.ca-cert")).isFalse();
		assertThat(env.containsProperty("openfle.master-keys[0].id")).isFalse();
		assertThat(env.containsProperty("openfle.active-master-key")).isFalse();
	}

	@Test
	void openBao_withDataSecret_keepsTheLocalKeyReadable_andOpenBaoActive() {
		MockEnvironment env = process(openBao().withProperty("hinata.data-secret", SECRET));

		assertThat(env.getProperty("openfle.master-keys[0].id")).isEqualTo(HinataMasterKey.ID);
		assertThat(env.getProperty("openfle.openbao.address")).isEqualTo(ADDRESS);
		assertThat(env.containsProperty("openfle.active-master-key")).isFalse();
	}

	@Test
	void local_withOpenBaoStillSet_keepsOpenBaoReadable_andTheLocalKeyActive() {
		MockEnvironment env = process(openBao().withProperty("hinata.kms.provider", "local")
				.withProperty("hinata.data-secret", SECRET));

		assertThat(env.getProperty("openfle.master-keys[0].id")).isEqualTo(HinataMasterKey.ID);
		assertThat(env.getProperty("openfle.openbao.address")).isEqualTo(ADDRESS);
		assertThat(env.getProperty("openfle.active-master-key")).isEqualTo(HinataMasterKey.ID);
	}

	@Test
	void openBao_withoutAddress_refusesToStart() {
		assertThatThrownBy(() -> process(new MockEnvironment().withProperty("hinata.kms.provider", "openbao")))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_KMS_ADDRESS");
	}

	@Test
	void unknownProvider_refusesToStart() {
		assertThatThrownBy(() -> process(new MockEnvironment().withProperty("hinata.kms.provider", "vault")
				.withProperty("hinata.data-secret", SECRET)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_KMS_PROVIDER")
				.hasMessageContaining("vault");
	}

	@Test
	void appRoleAndToken_andCaCertAndMount_areHandedOn() {
		MockEnvironment appRole = process(openBao().withProperty("hinata.kms.auth", "approle")
				.withProperty("hinata.kms.role-id", "role-1")
				.withProperty("hinata.kms.secret-id-file", "/run/secrets/openbao-secret-id")
				.withProperty("hinata.kms.ca-cert", "/run/secrets/openbao-ca.pem")
				.withProperty("hinata.kms.transit-mount", "kms/transit")
				.withProperty("hinata.kms.key-name", "hinata-asta"));
		MockEnvironment token = process(openBao().withProperty("hinata.kms.auth", "token")
				.withProperty("hinata.kms.token-file", "/run/secrets/openbao-token"));

		assertThat(appRole.getProperty("openfle.openbao.auth.method")).isEqualTo("approle");
		assertThat(appRole.getProperty("openfle.openbao.auth.role-id")).isEqualTo("role-1");
		assertThat(appRole.getProperty("openfle.openbao.auth.secret-id-file"))
				.isEqualTo("/run/secrets/openbao-secret-id");
		assertThat(appRole.getProperty("openfle.openbao.ca-cert")).isEqualTo("/run/secrets/openbao-ca.pem");
		assertThat(appRole.getProperty("openfle.openbao.mount")).isEqualTo("kms/transit");
		assertThat(appRole.getProperty("openfle.openbao.key")).isEqualTo("hinata-asta");
		assertThat(token.getProperty("openfle.openbao.auth.method")).isEqualTo("token");
		assertThat(token.getProperty("openfle.openbao.auth.token-file")).isEqualTo("/run/secrets/openbao-token");
	}

	@Test
	void settingsMadeExplicitlyForOpenFle_win() {
		MockEnvironment env = process(new MockEnvironment().withProperty("hinata.data-secret", SECRET)
				.withProperty("openfle.master-keys[0].id", "own"));

		assertThat(env.getProperty("openfle.master-keys[0].id")).isEqualTo("own");
	}

	private static MockEnvironment openBao() {
		return new MockEnvironment().withProperty("hinata.kms.provider", "openbao")
				.withProperty("hinata.kms.address", ADDRESS);
	}

	private static MockEnvironment process(MockEnvironment env) {
		new HinataKeyService().postProcessEnvironment(env, null);
		return env;
	}
}
