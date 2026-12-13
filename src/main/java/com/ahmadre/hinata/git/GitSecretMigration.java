package com.ahmadre.hinata.git;

import com.ahmadre.hinata.project.Project;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * Carries Git secrets stored in the old format (no {@code v1:} prefix, key derived from
 * the bare secret or from the placeholder in the public source) over into the current
 * {@link TokenCipher} format, once after startup.
 *
 * <p>Runs only with a real token secret configured; without one there is no key to
 * carry anything over to, and old values stay readable as they are. Each value is
 * rewritten with a targeted update that only applies while the stored value is still the
 * one that was read, so a concurrent change is never overwritten. The log line names
 * how many values were carried over and how many could not be read, never a value.
 */
@Slf4j
@Component
@Order(45)
@RequiredArgsConstructor
public class GitSecretMigration implements ApplicationRunner {

	static final String SESSIONS = "git_oauth_sessions";

	/** Fields on a repository connection and what their values are for. */
	private static final Map<String, String> REPO_FIELDS = Map.of(
			"encryptedToken", TokenCipher.TOKEN,
			"encryptedWebhookSecret", TokenCipher.WEBHOOK);

	private final MongoTemplate mongo;
	private final TokenCipher cipher;
	private final GitIntegrationSettings config;

	/** What one run did, per collection. */
	record Result(int projectsCarried, int projectsUnreadable, int sessionsCarried, int sessionsUnreadable) {
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!config.tokenSecretConfigured()) {
			log.info("GitSecretMigration: no Git token secret configured, stored Git secrets stay as they are");
			return;
		}
		migrate();
	}

	Result migrate() {
		int[] projects = new int[2];
		String projectCollection = mongo.getCollectionName(Project.class);
		Query withGit = new Query(new Criteria().orOperator(where("git").ne(null), where("extraRepos.0").exists(true)));
		withGit.fields().include("git").include("extraRepos");
		for (Document project : mongo.find(withGit, Document.class, projectCollection)) {
			Object id = project.get("_id");
			if (project.get("git") instanceof Document git) {
				carryRepo(projectCollection, id, "git.", git, projects);
			}
			if (project.get("extraRepos") instanceof List<?> extras) {
				for (int i = 0; i < extras.size(); i++) {
					if (extras.get(i) instanceof Document repo) {
						carryRepo(projectCollection, id, "extraRepos." + i + ".", repo, projects);
					}
				}
			}
		}
		int[] sessions = new int[2];
		Query withToken = new Query(where("encryptedToken").type(2));
		withToken.fields().include("encryptedToken");
		for (Document session : mongo.find(withToken, Document.class, SESSIONS)) {
			carry(SESSIONS, session.get("_id"), "encryptedToken", session.getString("encryptedToken"),
					TokenCipher.OAUTH_SESSION, sessions);
		}
		Result result = new Result(projects[0], projects[1], sessions[0], sessions[1]);
		log.info("GitSecretMigration: projects carried over {}, unreadable {}; OAuth sessions carried over {}, unreadable {}",
				result.projectsCarried(), result.projectsUnreadable(), result.sessionsCarried(), result.sessionsUnreadable());
		return result;
	}

	private void carryRepo(String collection, Object id, String prefix, Document repo, int[] counts) {
		REPO_FIELDS.forEach((field, purpose) -> {
			if (repo.get(field) instanceof String stored) {
				carry(collection, id, prefix + field, stored, purpose, counts);
			}
		});
	}

	/** counts[0]: carried over, counts[1]: unreadable. */
	private void carry(String collection, Object id, String path, String stored, String purpose, int[] counts) {
		if (TokenCipher.isCurrent(stored)) {
			return;
		}
		String plain;
		try {
			plain = cipher.decrypt(stored, purpose);
		}
		catch (IllegalArgumentException _) {
			counts[1]++;
			return;
		}
		Query unchanged = new Query(where("_id").is(id).and(path).is(stored));
		if (mongo.updateFirst(unchanged, Update.update(path, cipher.encrypt(plain, purpose)), collection)
				.getModifiedCount() == 1) {
			counts[0]++;
		}
	}
}
