package com.ahmadre.hinata.crypto;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * Encrypts the values of {@link EncryptedFields} that are still stored as plaintext,
 * once after startup, when {@code HINATA_DATA_SECRET} is set.
 *
 * <p>It works on the raw documents, so no mapping touches the values on the way. Each
 * value is rewritten with a targeted update that only applies while the stored value
 * is still the one that was read, so a concurrent change is never overwritten. The log
 * line names how many values of each field were encrypted, never a value.
 */
@Slf4j
@Component
@Order(44)
@RequiredArgsConstructor
public class DataSecretMigration implements ApplicationRunner {

	private static final Pattern ENCRYPTED = Pattern.compile("^" + Pattern.quote(DataCipher.VERSION));

	private final MongoTemplate mongo;
	private final DataCipher cipher;

	@Override
	public void run(ApplicationArguments args) {
		if (!cipher.isConfigured()) {
			log.info("DataSecretMigration: HINATA_DATA_SECRET is not set, secrets in the database stay as they are");
			return;
		}
		Map<String, Integer> counts = migrate();
		log.info("DataSecretMigration: encrypted {}", counts.entrySet().stream()
				.map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining(", ")));
	}

	/** Encrypts every plaintext value; returns how many per field id, in {@link EncryptedFields#ALL} order. */
	Map<String, Integer> migrate() {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (EncryptedFields.Field field : EncryptedFields.ALL) {
			int done = 0;
			Query plaintext = new Query(where(field.path()).type(2).ne("").not().regex(ENCRYPTED));
			plaintext.fields().include(field.path());
			for (Document document : mongo.find(plaintext, Document.class, field.collection())) {
				String plain = document.getEmbedded(Arrays.asList(field.path().split("\\.")), String.class);
				Query unchanged = new Query(where("_id").is(document.get("_id")).and(field.path()).is(plain));
				Update encrypted = Update.update(field.path(), cipher.encrypt(plain, field.id()));
				if (mongo.updateFirst(unchanged, encrypted, field.collection()).getModifiedCount() == 1) {
					done++;
				}
			}
			counts.put(field.id(), done);
		}
		return counts;
	}
}
