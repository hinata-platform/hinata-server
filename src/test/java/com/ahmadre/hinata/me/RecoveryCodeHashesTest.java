package com.ahmadre.hinata.me;

import com.ahmadre.hinata.config.PasswordHashing;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Recovery codes go through the same encoder as passwords: codes stored as BCrypt before the
 * switch still work once, and new sets are Argon2id.
 */
class RecoveryCodeHashesTest {

	private final UserRepository users = mock(UserRepository.class);
	private final RecoveryCodeService codes = new RecoveryCodeService(PasswordHashing.encoder(), users);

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
		verify(users, org.mockito.Mockito.times(2)).save(user);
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
