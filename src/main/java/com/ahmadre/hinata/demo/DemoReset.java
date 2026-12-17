package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.storage.StorageService;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * Rebuilds a review instance on a schedule ({@code hinata.demo.reset-cron}, read in
 * {@code hinata.demo.reset-zone}), so what reviewers leave behind is gone by the next day.
 *
 * <p>A restart deletes nothing. The reset waits while somebody other than the personas was active
 * in the last {@link #ACTIVE_WINDOW} (a reviewer mid-review), and runs regardless once it is
 * {@link #LONGEST_DELAY} late. It only touches a database that carries the demo mark. Every tick
 * also puts the two review accounts back in shape ({@link DemoReviewSeed#keepUsable()}).
 *
 * <p>Every collection is emptied except those that make the instance what it is: its settings,
 * the Connect enrolment, the keys (OpenFLE's data keys among them, without which the kept
 * encrypted values could not be read again), the applied migrations, the holiday calendars and
 * the Apple grants still to be revoked. The objects in the storage go too, when the bucket is a
 * demo bucket (its name contains "demo"). Then the workspace is seeded again, and every account
 * that existed is announced as deleted, which revokes the Apple grants of reviewers' own Apple IDs.
 */
@Slf4j
@Component
@Profile("demo")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "hinata.demo.seed", havingValue = "true")
class DemoReset {

	/** Activity this recent by somebody other than the personas holds the reset back. */
	static final Duration ACTIVE_WINDOW = Duration.ofMinutes(90);
	/** A reset held back this long runs anyway. */
	static final Duration LONGEST_DELAY = Duration.ofHours(24);

	/** The personas of the demo workspace; nobody signs in as them, their sessions never hold a reset. */
	static final Set<String> PERSONAS = Set.of("tomas", "lena", "amara", "mei", "jonas");

	/**
	 * Never emptied. Beside the instance's own state ({@code server_settings}, the Connect enrolment,
	 * keys, migrations, the mark) the holiday calendars, which the platform fills once at start, and
	 * the Apple grants, which the deletion announced below revokes and drops itself.
	 */
	static final Set<String> KEPT = Set.of(
			"server_settings", "connect_enrollment", "connect_handshake", "social_key", "social_apple_tokens",
			"hinata_key_rotations", "migrations", DemoMarker.COLLECTION, "holiday_calendars", "holidays",
			"time_off_retention_runs", "time_off_year_runs", "time_retention_runs");

	/** Where OpenFLE keeps its data keys and field register, as it reads them itself. */
	static final String KEY_COLLECTION = "openfle.key-collection";
	static final String FIELDS_COLLECTION = "openfle.fields-collection";

	private final HinataProperties properties;
	private final DemoMarker marker;
	private final DemoSeeder seeder;
	private final DemoReviewSeed reviewSeed;
	private final Environment environment;
	private final MongoTemplate mongo;
	private final StorageService storage;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	/** The due reset of the last tick that held it back, so the log says so once. */
	private Instant heldBack;

	/** Asks every five minutes whether a reset is due; the cron decides when. */
	@Scheduled(cron = "0 */5 * * * *")
	public void tick() {
		try {
			if (marker.present()) {
				reviewSeed.keepUsable();
			}
		} catch (RuntimeException ex) {
			log.error("[demo] checking the review accounts failed; trying again on the next tick", ex);
		}
		try {
			tick(clock.instant());
		} catch (RuntimeException ex) {
			log.error("[demo] scheduled reset failed; trying again on the next tick", ex);
		}
	}

	/** Resets when one is due at [now] and nobody holds it back; true when it ran. */
	synchronized boolean tick(Instant now) {
		Instant due = due().orElse(null);
		if (due == null || due.isAfter(now)) {
			return false;
		}
		if (now.isBefore(due.plus(LONGEST_DELAY)) && somebodyActive(now)) {
			if (!due.equals(heldBack)) {
				log.info("[demo] reset held back: a review account was active in the last {} minutes",
						ACTIVE_WINDOW.toMinutes());
				heldBack = due;
			}
			return false;
		}
		reset(now);
		return true;
	}

	/** When the next reset after the last build falls due; empty without a schedule or a mark. */
	java.util.Optional<Instant> due() {
		String cron = properties.getDemo().getResetCron();
		if (cron == null || cron.isBlank() || "-".equals(cron.strip())) {
			return java.util.Optional.empty();
		}
		ZoneId zone = ZoneId.of(properties.getDemo().getResetZone());
		CronExpression expression = CronExpression.parse(cron.strip());
		return marker.lastBuiltAt().map(built -> {
			var next = expression.next(built.atZone(zone));
			return next == null ? null : next.toInstant();
		});
	}

	/** Whether an account other than the personas used a session within {@link #ACTIVE_WINDOW} of [now]. */
	boolean somebodyActive(Instant now) {
		List<String> personaIds = mongo.find(Query.query(Criteria.where("username").in(PERSONAS)), User.class)
				.stream().map(User::getId).toList();
		return mongo.exists(Query.query(Criteria.where("lastActiveAt").gte(now.minus(ACTIVE_WINDOW))
				.and("userId").nin(personaIds)), "sessions");
	}

	/** Empties the workspace and seeds it again; nothing at all without the demo mark. */
	void reset(Instant now) {
		if (!marker.present()) {
			log.error("[demo] the database carries no demo mark — not resetting it");
			return;
		}
		log.info("[demo] resetting the review workspace");
		List<String> accounts = mongo.findDistinct(new Query(), "_id", User.class, Object.class).stream()
				.map(String::valueOf).toList();
		empty();
		emptyStorage();
		seeder.seedWorkspace();
		marker.reset(now);
		heldBack = null;
		// After the new workspace stands, one at a time: a listener that fails must neither leave
		// the instance empty nor keep the other accounts' Apple grants from being revoked.
		for (String id : accounts) {
			try {
				events.publishEvent(new UserService.UserDeletedEvent(id));
			} catch (RuntimeException ex) {
				log.warn("[demo] cleaning up after a removed account failed: {}", ex.getClass().getSimpleName());
			}
		}
		log.info("[demo] review workspace rebuilt; {} accounts removed", accounts.size());
	}

	/** {@link #KEPT} and the collections OpenFLE keeps its keys and field register in. */
	Set<String> kept() {
		Set<String> kept = new java.util.HashSet<>(KEPT);
		kept.add(environment.getProperty(KEY_COLLECTION, "openfle_keys"));
		kept.add(environment.getProperty(FIELDS_COLLECTION, "openfle_fields"));
		return Set.copyOf(kept);
	}

	/**
	 * Empties every collection outside {@link #kept()}. Emptied rather than dropped, so the indexes
	 * Spring Data made at start stay (see {@code DemoSeeder.resetWorkspace}).
	 */
	private void empty() {
		Set<String> kept = kept();
		for (String name : mongo.getCollectionNames()) {
			if (name.startsWith("system.") || kept.contains(name)) {
				continue;
			}
			if ("time_off_types".equals(name)) {
				// The built-in absence types stay; the module makes them once, at start.
				mongo.getCollection(name).deleteMany(new Document("systemKey", new Document("$exists", false)));
				continue;
			}
			mongo.getCollection(name).deleteMany(new Document());
		}
	}

	/** Deletes every stored object, but only from a bucket named as a demo one. */
	private void emptyStorage() {
		if (!storage.isConfigured()) {
			return;
		}
		String bucket = properties.getStorage().getBucket();
		if (bucket == null || !bucket.toLowerCase(java.util.Locale.ROOT).contains("demo")) {
			log.warn("[demo] stored objects kept: the bucket is not named as a demo bucket");
			return;
		}
		try {
			for (StorageService.ObjectInfo object : storage.list("")) {
				storage.delete(object.key());
			}
		} catch (RuntimeException ex) {
			log.warn("[demo] emptying the bucket failed: {}", ex.getMessage());
		}
	}
}
