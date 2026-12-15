package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.notification.ConnectEnrollmentRepository;
import com.ahmadre.hinata.notification.ConnectEnrollments;
import com.ahmadre.hinata.notification.GatewayService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/**
 * What every social sign-in test shares: one MongoDB, one stand-in for Connect and one Spring
 * context, so the classes do not each start their own. Each test starts enrolled with a verified
 * domain and Connect offering both providers; a test changes that where it is the point.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=true",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		"hinata.mail.from=hinata@mail.example.org",
		"hinata.cors.allowed-origins=https://app.example.org"
})
@Testcontainers(disabledWithoutDocker = true)
abstract class SocialIntegrationSupport {

	/** Started once for every class here: they share one Spring context, which must not lose it. */
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	static {
		MONGO.start();
	}

	static final FakeConnect CONNECT = new FakeConnect();

	static final String STATUS_BOTH = """
			{"domainVerified":true,"socialApple":true,"socialGoogle":true,"appleRelaySender":true}""";

	@DynamicPropertySource
	static void connect(DynamicPropertyRegistry registry) {
		registry.add("hinata.gateway.base-url", CONNECT::baseUrl);
	}

	@Autowired
	protected MongoTemplate mongo;
	@Autowired
	protected GatewayService gateway;
	@Autowired
	protected ConnectEnrollmentRepository enrollments;
	@Autowired
	protected SocialGateway socialGateway;

	@BeforeEach
	void enrolledWithBothProviders() {
		CONNECT.reset();
		CONNECT.answer("/register/status", 200, STATUS_BOTH);
		ConnectEnrollments.enroll(gateway, enrollments, true);
		socialGateway.refresh();
	}
}
