package com.ahmadre.hinata.config;

import com.ahmadre.hinata.common.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Lets only as many hashes run at once as the heap can hold.
 *
 * <p>An Argon2id hash takes {@link PasswordHashing#MEMORY_BYTES} of heap while it runs. The server
 * runs with a quarter of its container's memory as heap (512 MiB in a 2 GiB pod), and eight hashes
 * at once ran out of that in a measurement. So at most a quarter of the heap goes to hashing, and
 * never more hashes than there are processors. A caller that finds every permit taken waits up to
 * {@link #MAX_WAIT}; after that the request is refused as too many requests, which the sign-in does
 * not count as a failed attempt.
 */
@Slf4j
public final class BoundedPasswordEncoder implements PasswordEncoder {

	/** How long a hash waits for a permit before the request is refused. */
	public static final Duration MAX_WAIT = Duration.ofSeconds(10);

	private final PasswordEncoder delegate;
	private final Semaphore permits;
	private final long maxWaitMillis;

	BoundedPasswordEncoder(PasswordEncoder delegate, int permits, Duration maxWait) {
		this.delegate = delegate;
		this.permits = new Semaphore(permits, true);
		this.maxWaitMillis = maxWait.toMillis();
	}

	/** Sized for the heap and processors of this JVM. */
	public static BoundedPasswordEncoder forThisJvm(PasswordEncoder delegate) {
		long maxHeap = Runtime.getRuntime().maxMemory();
		int cpus = Runtime.getRuntime().availableProcessors();
		int permits = permitsFor(maxHeap, cpus);
		log.info("Password hashing: Argon2id with {} MiB each, at most {} at once (heap {} MiB, {} processors)",
				PasswordHashing.MEMORY_BYTES >> 20, permits, maxHeap >> 20, cpus);
		return new BoundedPasswordEncoder(delegate, permits, MAX_WAIT);
	}

	/** A quarter of the heap in hashes, at most one per processor, at least one. */
	static int permitsFor(long maxHeapBytes, int cpus) {
		long byHeap = maxHeapBytes / 4 / PasswordHashing.MEMORY_BYTES;
		return (int) Math.max(1, Math.min(cpus, byHeap));
	}

	@Override
	public String encode(CharSequence rawPassword) {
		if (rawPassword == null) {
			return null;
		}
		return withPermit(() -> delegate.encode(rawPassword));
	}

	@Override
	public boolean matches(CharSequence rawPassword, String encodedPassword) {
		if (rawPassword == null || encodedPassword == null || encodedPassword.isEmpty()) {
			// Nothing to hash: the delegate answers false right away.
			return delegate.matches(rawPassword, encodedPassword);
		}
		return withPermit(() -> delegate.matches(rawPassword, encodedPassword));
	}

	@Override
	public boolean upgradeEncoding(String encodedPassword) {
		return delegate.upgradeEncoding(encodedPassword);
	}

	private <T> T withPermit(Supplier<T> hashing) {
		boolean acquired;
		try {
			acquired = permits.tryAcquire(maxWaitMillis, TimeUnit.MILLISECONDS);
		}
		catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw busy();
		}
		if (!acquired) {
			log.warn("Password hashing: no permit within {} ms, request refused", maxWaitMillis);
			throw busy();
		}
		try {
			return hashing.get();
		}
		finally {
			permits.release();
		}
	}

	private static ApiException busy() {
		return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "error.rateLimited");
	}
}
