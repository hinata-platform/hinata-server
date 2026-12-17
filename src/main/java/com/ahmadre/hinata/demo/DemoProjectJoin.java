package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.user.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * On a review instance, every account that joins becomes a member of the projects named in
 * {@code hinata.demo.join-projects}, so a reviewer who signs in with Apple or Google finds the
 * sample work right away. The whole instance holds sample data only.
 */
@Slf4j
@Component
@Profile("demo")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "hinata.demo.seed", havingValue = "true")
class DemoProjectJoin {

	private final HinataProperties properties;
	private final MongoTemplate mongo;

	@EventListener
	public void onJoined(UserService.UserJoinedEvent event) {
		try {
			join(event.userId());
		} catch (RuntimeException ex) {
			// A sign-in must not fail on the sample projects.
			log.warn("[demo] adding a new account to the demo projects failed: {}", ex.getClass().getSimpleName());
		}
	}

	/** Makes [userId] a member of every configured project that exists. */
	void join(String userId) {
		List<String> keys = keys();
		if (keys.isEmpty()) {
			return;
		}
		mongo.updateMulti(Query.query(Criteria.where("key").in(keys)),
				new Update().addToSet("memberIds", userId), Project.class);
	}

	private List<String> keys() {
		return properties.getDemo().getJoinProjects().stream()
				.filter(key -> key != null && !key.isBlank())
				.map(key -> key.strip().toUpperCase(Locale.ROOT))
				.toList();
	}
}
