package com.ahmadre.hinata.demo;

import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Date;
import java.util.Optional;

/**
 * The mark a database gets when the demo is seeded into it, in {@value #COLLECTION}.
 *
 * <p>Under the {@code demo} profile the seeder only writes into an empty database or a marked one,
 * and the scheduled reset only wipes a marked one: a review instance wired to a database that holds
 * real data does nothing to it.
 */
@Component
class DemoMarker {

	static final String COLLECTION = "demo_instance";
	static final String ID = "default";

	private final MongoTemplate mongo;

	DemoMarker(MongoTemplate mongo) {
		this.mongo = mongo;
	}

	boolean present() {
		return find().isPresent();
	}

	/** Marks the database as seeded at [now]; a mark already there keeps its first date. */
	void seeded(Instant now) {
		mongo.getCollection(COLLECTION).updateOne(new Document("_id", ID),
				new Document("$setOnInsert", new Document("seededAt", Date.from(now))),
				new com.mongodb.client.model.UpdateOptions().upsert(true));
	}

	/** Records a reset at [now]. */
	void reset(Instant now) {
		mongo.getCollection(COLLECTION).updateOne(new Document("_id", ID),
				new Document("$set", new Document("resetAt", Date.from(now))));
	}

	/** When the workspace was last built: the last reset, else the first seed; empty without a mark. */
	Optional<Instant> lastBuiltAt() {
		return find().map(mark -> {
			Date at = mark.getDate("resetAt");
			if (at == null) {
				at = mark.getDate("seededAt");
			}
			return at == null ? Instant.EPOCH : at.toInstant();
		});
	}

	private Optional<Document> find() {
		return Optional.ofNullable(mongo.getCollection(COLLECTION).find(new Document("_id", ID)).first());
	}
}
