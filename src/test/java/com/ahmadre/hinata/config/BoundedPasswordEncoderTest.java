package com.ahmadre.hinata.config;

import com.ahmadre.hinata.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Argon2id takes 64 MiB of heap per hash. The server runs with a quarter of its pod's memory as
 * heap, 512 MiB, and eight hashes at once ran out of it in a measurement. The gate lets only as
 * many run at once as a quarter of the heap holds.
 */
class BoundedPasswordEncoderTest {

	private static final long MIB = 1024L * 1024;

	@Test
	void permitsFor_takesAQuarterOfTheHeap_andNeverMoreThanTheCpus() {
		assertThat(BoundedPasswordEncoder.permitsFor(512 * MIB, 4)).isEqualTo(2);
		assertThat(BoundedPasswordEncoder.permitsFor(1024 * MIB, 4)).isEqualTo(4);
		assertThat(BoundedPasswordEncoder.permitsFor(8192 * MIB, 4)).isEqualTo(4);
		assertThat(BoundedPasswordEncoder.permitsFor(8192 * MIB, 16)).isEqualTo(16);
	}

	@Test
	void permitsFor_aSmallHeap_stillAllowsOne() {
		assertThat(BoundedPasswordEncoder.permitsFor(256 * MIB, 4)).isEqualTo(1);
		assertThat(BoundedPasswordEncoder.permitsFor(64 * MIB, 8)).isEqualTo(1);
		assertThat(BoundedPasswordEncoder.permitsFor(512 * MIB, 0)).isEqualTo(1);
	}

	@Test
	void matches_from16ThreadsAtOnce_neverRunsMoreThanThePermits() throws Exception {
		SlowEncoder slow = new SlowEncoder(Duration.ofMillis(40));
		BoundedPasswordEncoder bounded = new BoundedPasswordEncoder(slow, 2, Duration.ofSeconds(10));
		ExecutorService pool = Executors.newFixedThreadPool(16);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Boolean>> results = new ArrayList<>();
		try {
			for (int i = 0; i < 16; i++) {
				results.add(pool.submit(() -> {
					start.await();
					return bounded.matches("pw", "hash");
				}));
			}
			start.countDown();
			for (Future<Boolean> result : results) {
				assertThat(result.get(10, TimeUnit.SECONDS)).isTrue();
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(slow.calls.get()).isEqualTo(16);
		assertThat(slow.mostAtOnce.get()).isEqualTo(2);
	}

	@Test
	void encode_whenAllPermitsStayTaken_refusesAfterTheWait_asTooManyRequests() throws Exception {
		CountDownLatch inside = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		PasswordEncoder blocking = new SlowEncoder(Duration.ZERO) {
			@Override
			public String encode(CharSequence raw) {
				inside.countDown();
				await(release);
				return "hash";
			}
		};
		BoundedPasswordEncoder bounded = new BoundedPasswordEncoder(blocking, 1, Duration.ofMillis(200));
		Thread holder = new Thread(() -> bounded.encode("pw"));
		holder.start();
		try {
			assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

			assertThatThrownBy(() -> bounded.encode("pw"))
					.isInstanceOfSatisfying(ApiException.class, refused -> {
						assertThat(refused.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
						assertThat(refused.getMessageKey()).isEqualTo("error.rateLimited");
					});
		}
		finally {
			release.countDown();
			holder.join(5000);
		}
		assertThat(bounded.encode("pw")).as("the permit came back").isEqualTo("hash");
	}

	@Test
	void permit_isReturned_whenTheHashThrows() {
		PasswordEncoder failing = new SlowEncoder(Duration.ZERO) {
			@Override
			public boolean matches(CharSequence raw, String encoded) {
				throw new IllegalStateException("broken");
			}
		};
		BoundedPasswordEncoder bounded = new BoundedPasswordEncoder(failing, 1, Duration.ofMillis(100));

		for (int i = 0; i < 3; i++) {
			assertThatThrownBy(() -> bounded.matches("pw", "hash")).isInstanceOf(IllegalStateException.class);
		}
	}

	@Test
	void upgradeEncoding_andANullPassword_needNoPermit() {
		SlowEncoder slow = new SlowEncoder(Duration.ZERO);
		BoundedPasswordEncoder bounded = new BoundedPasswordEncoder(slow, 1, Duration.ofMillis(100));

		assertThat(bounded.upgradeEncoding("$2a$04$abc")).isTrue();
		assertThat(bounded.encode(null)).isNull();
		assertThat(slow.calls.get()).isZero();
	}

	/** Counts calls and the most that ran at the same time. */
	private static class SlowEncoder implements PasswordEncoder {

		final AtomicInteger calls = new AtomicInteger();
		final AtomicInteger running = new AtomicInteger();
		final AtomicInteger mostAtOnce = new AtomicInteger();
		private final Duration each;

		SlowEncoder(Duration each) {
			this.each = each;
		}

		@Override
		public String encode(CharSequence raw) {
			work();
			return "hash";
		}

		@Override
		public boolean matches(CharSequence raw, String encoded) {
			work();
			return true;
		}

		@Override
		public boolean upgradeEncoding(String encoded) {
			return true;
		}

		private void work() {
			calls.incrementAndGet();
			int now = running.incrementAndGet();
			mostAtOnce.accumulateAndGet(now, Math::max);
			try {
				Thread.sleep(each.toMillis());
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			finally {
				running.decrementAndGet();
			}
		}

		static void await(CountDownLatch latch) {
			try {
				latch.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}
}
