package com.ahmadre.hinata.me;

import com.ahmadre.hinata.config.PasswordHashing;
import com.ahmadre.hinata.user.User;
import com.mongodb.client.result.UpdateResult;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Recovery codes go through the same encoder as passwords: codes stored as BCrypt before the
 * switch still work once, and new sets are Argon2id.
 */
class RecoveryCodeHashesTest {

	private final MongoTemplate mongo = mock(MongoTemplate.class);
	private final RecoveryCodeService codes = new RecoveryCodeService(PasswordHashing.encoder(), mongo);

	{
		when(mongo.updateFirst(any(Query.class), any(Update.class), eq(User.class)))
				.thenReturn(UpdateResult.acknowledged(1, 1L, null));
	}

	@Test
	void consume_acceptsACodeStoredAsBcrypt_andOneStoredAsArgon2id_eachOnce() {
		String legacy = new BCryptPasswordEncoder(4).encode("AAAA1111");
		String current = codes.hashAll(List.of("bbbb 2222")).getFirst();
		User user = User.builder().recoveryCodeHashes(new ArrayList<>(List.of(legacy, current))).build();

		assertThat(current).startsWith("{argon2}");
		assertThat(codes.consume(user, "aaaa1111")).isTrue();
		assertThat(codes.consume(user, "BBBB2222")).isTrue();
		assertThat(user.getRecoveryCodeHashes()).isEmpty();
		assertThat(codes.consume(user, "AAAA1111")).as("single use").isFalse();
		verify(mongo, times(2)).updateFirst(any(Query.class), any(Update.class), eq(User.class));
	}

	@Test
	void consume_acceptsTheIssuedCode_withOrWithoutItsDash_inAnyCase() {
		List<String> hashes = codes.hashAll(List.of("ABCDE-FGH23", "JKLMN-PQR45", "STUVW-XYZ67"));
		User user = User.builder().recoveryCodeHashes(new ArrayList<>(hashes)).build();

		assertThat(codes.consume(user, "abcdefgh23")).isTrue();
		assertThat(codes.consume(user, " jklmn pqr45 ")).isTrue();
		assertThat(codes.consume(user, "STUVW\u2013XYZ67")).as("a typographic dash").isTrue();
		assertThat(user.getRecoveryCodeHashes()).isEmpty();
	}

	@Test
	void consume_isFalse_whenAnotherRequestSpentTheCodeFirst() {
		String hash = codes.hashAll(List.of("ABCDE-FGH23")).getFirst();
		User user = User.builder().recoveryCodeHashes(new ArrayList<>(List.of(hash))).build();
		when(mongo.updateFirst(any(Query.class), any(Update.class), eq(User.class)))
				.thenReturn(UpdateResult.acknowledged(1, 0L, null));

		assertThat(codes.consume(user, "ABCDE-FGH23")).isFalse();
	}

	@Test
	void consume_withAWrongCode_isFalse_forBothFormats() {
		String legacy = new BCryptPasswordEncoder(4).encode("AAAA1111");
		String current = codes.hashAll(List.of("BBBB2222")).getFirst();
		User user = User.builder().recoveryCodeHashes(new ArrayList<>(List.of(legacy, current))).build();

		assertThat(codes.consume(user, "CCCC3333")).isFalse();
		assertThat(user.getRecoveryCodeHashes()).hasSize(2);
	}
}
