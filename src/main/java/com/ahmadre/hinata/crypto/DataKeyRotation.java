package com.ahmadre.hinata.crypto;

import com.ahmadre.openfle.core.key.DataKeyStore;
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
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Rotates every data key once per label ({@code HINATA_KMS_ROTATE_DATA_KEYS}): a new active key per scope,
 * the stored values encrypted again under it, then the old keys deleted. The label is recorded in
 * {@value #COLLECTION} before anything changes, so a label runs once, also with several instances.
 */
@Slf4j
@Component
public class DataKeyRotation implements ApplicationRunner {

	/** The labels that ran, with start, end and the counts. */
	public static final String COLLECTION = "hinata_key_rotations";

	/**
	 * What one run did.
	 *
	 * @param scopes      data keys rotated, one per scope
	 * @param reencrypted values encrypted again under a new key
	 * @param retired     old data keys deleted
	 */
	public record Result(int scopes, long reencrypted, int retired) {
	}

	private final DataKeyStore store;
	private final KeyRotation rotation;
	private final FieldMigrator migrator;
	private final MongoTemplate mongo;
	private final String label;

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
		for (StoredDataKey key : store.findAll()) {
			if (key.state() == StoredDataKey.State.ACTIVE) {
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
		Result result = new Result(old.size(), reencrypted, retired);
		mongo.updateFirst(new Query(Criteria.where("_id").is(label)), new Update()
				.set("finishedAt", Instant.now()).set("scopes", result.scopes())
				.set("reencrypted", result.reencrypted()).set("retired", result.retired()), COLLECTION);
		log.info("Data key rotation {}: {} data keys rotated, {} values encrypted again, {} old data keys deleted",
				label, result.scopes(), result.reencrypted(), result.retired());
		return Optional.of(result);
	}
}
