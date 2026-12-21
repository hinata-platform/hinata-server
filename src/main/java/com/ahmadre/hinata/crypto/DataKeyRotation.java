package com.ahmadre.hinata.crypto;

import com.ahmadre.openfle.core.FieldContext;
import com.ahmadre.openfle.core.key.DataKeyStore;
import com.ahmadre.openfle.core.key.FieldStateSeal;
import com.ahmadre.openfle.core.key.StoredDataKey;
import com.ahmadre.openfle.mongodb.FieldMigrator;
import com.ahmadre.openfle.mongodb.KeyRotation;
import com.ahmadre.openfle.mongodb.MigrationReport;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rotates every data key once per label ({@code HINATA_KMS_ROTATE_DATA_KEYS}): a new active key per scope,
 * the stored values encrypted again under it, then the old keys deleted. The label is recorded in
 * {@value #COLLECTION} before anything changes, so a label runs once, also with several instances.
 *
 * <p>The key of the queryable fields (scope {@code default/det}) is replaced in two steps, because every instance
 * has to see the new key before values move to it: the run begins the change, and
 * {@link #finishPendingQueryableRekeys()} completes it once OpenFLE allows it. Until then these fields read but
 * neither write nor search. The finish also picks up a change begun before a restart.
 */
@Slf4j
@Component
public class DataKeyRotation implements ApplicationRunner {

	/** The labels that ran, with start, end and the counts. */
	public static final String COLLECTION = "hinata_key_rotations";

	/**
	 * What one run did.
	 *
	 * @param scopes          data keys rotated, one per scope
	 * @param queryableScopes key changes of queryable fields begun, finished later
	 * @param reencrypted     values encrypted again under a new key
	 * @param retired         old data keys deleted
	 */
	public record Result(int scopes, int queryableScopes, long reencrypted, int retired) {
	}

	/** A finish that left the old key in place is tried again after this long, not every minute. */
	private static final Duration RETRY_INCOMPLETE = Duration.ofHours(1);

	private final DataKeyStore store;
	private final KeyRotation rotation;
	private final FieldMigrator migrator;
	private final MongoTemplate mongo;
	private final String label;
	private final Map<String, Instant> incompleteSince = new ConcurrentHashMap<>();

	public DataKeyRotation(DataKeyStore store, KeyRotation rotation, FieldMigrator migrator, MongoTemplate mongo,
			@Value("${hinata.kms.rotate-data-keys:}") String label) {
		this.store = store;
		this.rotation = rotation;
		this.migrator = migrator;
		this.mongo = mongo;
		this.label = label;
	}

	@Override
	public void run(ApplicationArguments args) {
		run(label);
	}

	/**
	 * Rotates every data key, unless [label] is blank or ran before.
	 *
	 * @return what the run did, or empty if it did not run
	 */
	public Optional<Result> run(String label) {
		if (label == null || label.isBlank()) {
			return Optional.empty();
		}
		try {
			mongo.insert(new Document("_id", label).append("startedAt", Instant.now()), COLLECTION);
		}
		catch (DuplicateKeyException _) {
			log.info("Data key rotation {}: ran before, nothing to do", label);
			return Optional.empty();
		}
		List<UUID> old = new ArrayList<>();
		Set<String> queryableScopes = new TreeSet<>();
		for (StoredDataKey key : store.findAll()) {
			// the key of the register only seals entries of openfle_fields; OpenFLE keeps its old keys, which still
			// check the seals made with them
			if (key.state() != StoredDataKey.State.ACTIVE || key.scope().equals(FieldStateSeal.SCOPE)) {
				continue;
			}
			if (key.scope().endsWith(FieldContext.QUERYABLE_SUFFIX)) {
				queryableScopes.add(keyScopeOf(key.scope()));
			}
			else {
				old.add(key.id());
				rotation.rotateDataKey(key.scope());
			}
		}
		MigrationReport report = migrator.run();
		long reencrypted = report.byField().values().stream().mapToLong(MigrationReport.Counts::reencrypted).sum();
		int retired = 0;
		for (UUID id : old) {
			try {
				if (rotation.retireDataKey(id)) {
					retired++;
				}
			}
			catch (IllegalStateException e) {
				log.warn("Data key rotation {}: an old data key is still in use and stays: {}", label, e.getMessage());
			}
		}
		// Only now, after the migration: until the finish no value may lie under the new key of the queryable fields,
		// or an instance that has not seen that key yet would miss it in a search.
		int queryable = 0;
		for (String keyScope : queryableScopes) {
			if (beginQueryable(label, keyScope)) {
				queryable++;
			}
		}
		Result result = new Result(old.size(), queryable, reencrypted, retired);
		mongo.updateFirst(new Query(Criteria.where("_id").is(label)), new Update()
				.set("finishedAt", Instant.now()).set("scopes", result.scopes())
				.set("queryableScopes", result.queryableScopes())
				.set("reencrypted", result.reencrypted()).set("retired", result.retired()), COLLECTION);
		log.info("Data key rotation {}: {} data keys rotated, {} values encrypted again, {} old data keys deleted,"
				+ " {} key changes of queryable fields begun", label, result.scopes(), result.reencrypted(),
				result.retired(), result.queryableScopes());
		return Optional.of(result);
	}

	/**
	 * Finishes every begun key change of queryable fields that OpenFLE allows to finish now: the values move to the
	 * new key, the fields can be searched and written again, and the old key goes.
	 *
	 * @return the key scopes finished, such as {@code default}
	 */
	@Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
	public List<String> finishPendingQueryableRekeys() {
		Set<String> pending = new TreeSet<>();
		for (StoredDataKey key : store.findAll()) {
			if (key.state() == StoredDataKey.State.DECRYPT_ONLY && key.scope().endsWith(FieldContext.QUERYABLE_SUFFIX)) {
				pending.add(keyScopeOf(key.scope()));
			}
		}
		incompleteSince.keySet().retainAll(pending);
		List<String> finished = new ArrayList<>();
		for (String keyScope : pending) {
			Instant since = incompleteSince.get(keyScope);
			if (since != null && Instant.now().isBefore(since.plus(RETRY_INCOMPLETE))) {
				continue;
			}
			MigrationReport report;
			try {
				report = rotation.finishQueryableRekey(keyScope);
			}
			catch (IllegalStateException _) {
				// Too early: some instance may still write with the old key. The next run tries again.
				continue;
			}
			if (store.findAll().stream().anyMatch(key -> key.state() == StoredDataKey.State.DECRYPT_ONLY
					&& key.scope().equals(keyScope + FieldContext.QUERYABLE_SUFFIX))) {
				// OpenFLE kept the old key and said why; try again later.
				incompleteSince.put(keyScope, Instant.now());
				continue;
			}
			long moved = report.byField().values().stream().mapToLong(MigrationReport.Counts::reencrypted).sum();
			log.info("Data key rotation: key change of the queryable fields of {} finished, {} values encrypted again",
					keyScope, moved);
			finished.add(keyScope);
		}
		return finished;
	}

	private boolean beginQueryable(String label, String keyScope) {
		try {
			Instant earliest = rotation.beginQueryableRekey(keyScope);
			log.info("Data key rotation {}: key change of the queryable fields of {} begun; they read but neither"
					+ " write nor search until it finishes, at the earliest {}", label, keyScope, earliest);
			return true;
		}
		catch (IllegalStateException _) {
			log.warn("Data key rotation {}: the key of the queryable fields of {} is still being replaced from an"
					+ " earlier run and is not replaced again", label, keyScope);
			return false;
		}
	}

	private static String keyScopeOf(String scope) {
		return scope.substring(0, scope.length() - FieldContext.QUERYABLE_SUFFIX.length());
	}
}
