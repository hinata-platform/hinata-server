package com.ahmadre.hinata.notification;

import com.ahmadre.hinata.auth.CurrentUser;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.timetracking.RunningTimer;
import com.ahmadre.hinata.timetracking.TimeTrackingSettings;
import com.ahmadre.hinata.timetracking.TimerLiveActivityPush;
import com.ahmadre.hinata.user.UserService;
import com.ahmadre.openfle.mongodb.FieldMigrator;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Device tokens since HIN-103: two kinds in one collection, old documents still
 * readable, Live Activity tokens short-lived and out of reach of notifications,
 * and nothing left behind when an account is deleted.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		// Far above what the tests here register; the budget has a test of its own.
		"hinata.rate-limit.live-activity-registrations-per-hour=1000",
		"hinata.time-tracking.advanced-enabled=true",
		"hinata.ics.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class DeviceTokenIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired
	private MongoTemplate mongo;

	@Autowired
	private FieldMigrator migrator;
	@MockitoSpyBean
	private DeviceTokenRepository devices;
	@Autowired
	private DeviceController controller;
	@Autowired
	private PushService push;
	@Autowired
	private TimerLiveActivityPush liveActivities;
	@Autowired
	private LiveActivityKeys keys;
	@Autowired
	private ApplicationEventPublisher events;
	@Autowired
	private org.springframework.context.ApplicationContext context;

	@MockitoBean
	private CurrentUser currentUser;
	@MockitoBean
	private GatewayService gateway;
	@MockitoSpyBean
	private TimeTrackingSettings timeTracking;

	@BeforeEach
	void reset() {
		mongo.getCollection("device_tokens").deleteMany(new Document());
		when(currentUser.requireId()).thenReturn("user-1");
		when(gateway.registered()).thenReturn(true);
	}

	/** A Live Activity token as APNs hands it out: hex. */
	private static final String ACTIVITY_TOKEN = "a1b2c3d4e5f60718293a4b5c6d7e8f90";

	private static String la(int i) {
		return String.format("bbbb%012x", i);
	}

	private static String key() {
		byte[] key = new byte[32];
		new SecureRandom().nextBytes(key);
		return Base64.getEncoder().encodeToString(key);
	}

	private void registerActivity(String token, String activityId) {
		registerActivity(token, activityId, "fcm-of-the-phone");
	}

	private void registerActivity(String token, String activityId, String fcmToken) {
		controller.register(new DeviceController.RegisterRequest(token, "ios", "liveActivityUpdate",
				activityId, key(), fcmToken));
	}

	@Test
	void aTokenStoredBeforeKindsExistedLoadsAsAPushToken() {
		// Exactly what a 1.x server wrote: no kind, no expiry, no activity, the token in plaintext. It goes in past
		// the application's client, which refuses plaintext in the token field, and the migration carries it over.
		try (MongoClient raw = MongoClients.create(MONGO.getConnectionString())) {
			raw.getDatabase(mongo.getDb().getName()).getCollection("device_tokens").insertOne(new Document("userId", "user-1")
					.append("token", "fcm-old").append("platform", "android")
					.append("createdAt", new Date()).append("lastSeenAt", new Date()));
		}
		migrator.run();

		DeviceToken old = devices.findByToken("fcm-old").orElseThrow();

		assertThat(old.getKind()).isEqualTo(DeviceToken.Kind.PUSH);
		assertThat(old.isLiveActivity()).isFalse();
		assertThat(devices.findByUserIdAndKindNot("user-1", DeviceToken.Kind.LIVE_ACTIVITY_UPDATE))
				.extracting(DeviceToken::getToken).containsExactly("fcm-old");
	}

	@Test
	void aNotificationNeverReachesALiveActivityToken() {
		controller.register(new DeviceController.RegisterRequest("fcm-phone", "ios", null, null, null, null));
		registerActivity(ACTIVITY_TOKEN, "ref-1");

		push.sendToUser("user-1", "Title", "Body", "/issues/1");

		verify(gateway, timeout(5_000)).push(eq("fcm-phone"), any(), any(), any(), any());
		verify(gateway, never()).push(eq(ACTIVITY_TOKEN), any(), any(), any(), any());
	}

	@Test
	void theContentKeyIsStoredEncryptedAndOpensOnlyForItsOwner() {
		registerActivity(ACTIVITY_TOKEN, "ref-1");

		DeviceToken stored = devices.findByToken(ACTIVITY_TOKEN).orElseThrow();

		assertThat(stored.getKind()).isEqualTo(DeviceToken.Kind.LIVE_ACTIVITY_UPDATE);
		assertThat(stored.getContentKey()).startsWith("v1:");
		assertThat(keys.open(stored)).hasSize(32);
		assertThat(stored.getExpiresAt()).isAfter(Instant.now().plusSeconds(27 * 3600));
		stored.setUserId("user-2");
		assertThatThrownBy(() -> keys.open(stored)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void aRegistrationWithoutAUsableKeyIsRefused() {
		assertThatThrownBy(() -> controller.register(new DeviceController.RegisterRequest("t", "ios",
				"liveActivityUpdate", "ref-1", "c2hvcnQ=", "fcm"))).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> controller.register(new DeviceController.RegisterRequest("t", "ios",
				"liveActivityUpdate", "../../etc", key(), "fcm"))).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> controller.register(new DeviceController.RegisterRequest("t", "ios",
				"somethingElse", null, null, null))).isInstanceOf(ApiException.class);
		// Not an APNs token: too short, not hex, or far too long.
		for (String token : List.of("abc123", "not-a-token-at-all-zz", "a".repeat(513))) {
			assertThatThrownBy(() -> registerActivity(token, "ref-1")).isInstanceOfSatisfying(ApiException.class,
					ex -> assertThat(ex.getMessageKey()).isEqualTo("error.device.invalid"));
		}
		assertThat(devices.count()).isZero();
	}

	@Test
	void aLiveActivityIsRefusedWhileTheTimeModuleIsOff() {
		when(timeTracking.advancedEnabled()).thenReturn(false);

		assertThatThrownBy(() -> registerActivity("ab12cd34ef56ab78", "ref-1"))
				.isInstanceOfSatisfying(ApiException.class,
						ex -> assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND));
		assertThat(devices.count()).isZero();
	}

	@Test
	void aPushTokenMovesToTheAccountNowSignedInOnTheDevice() {
		// An account that left without signing out (offline, an expired session)
		// must not keep receiving on a device somebody else now uses.
		when(currentUser.requireId()).thenReturn("user-2");
		controller.register(new DeviceController.RegisterRequest("fcm-shared", "ios", null, null, null, null));
		when(currentUser.requireId()).thenReturn("user-1");

		controller.register(new DeviceController.RegisterRequest("fcm-shared", "ios", null, null, null, null));

		assertThat(devices.findByToken("fcm-shared").orElseThrow().getUserId()).isEqualTo("user-1");
		assertThat(devices.count()).isOne();
	}

	@Test
	void aPushRegistrationNeverTakesOverAnotherAccountsLiveActivityToken() {
		when(currentUser.requireId()).thenReturn("user-2");
		registerActivity(ACTIVITY_TOKEN, "activity-1");
		when(currentUser.requireId()).thenReturn("user-1");

		assertThatThrownBy(() -> controller.register(
				new DeviceController.RegisterRequest(ACTIVITY_TOKEN, "ios", null, null, null, null)))
				.isInstanceOf(ApiException.class);

		assertThat(devices.findByToken(ACTIVITY_TOKEN).orElseThrow().getUserId()).isEqualTo("user-2");
	}

	@Test
	void theSameTokenSentTwiceAtOnceIsStoredOnce() throws Exception {
		// The app's getToken() and onTokenRefresh both fire on the first launch.
		// Both lookups are held at a barrier until each has missed, so both
		// requests go on to insert and one of them always meets the unique index.
		CyclicBarrier bothLooked = new CyclicBarrier(2);
		AtomicInteger lookups = new AtomicInteger();
		doAnswer(call -> {
			// The repository is a proxy, so its real method cannot be called; same query.
			Optional<DeviceToken> found = Optional.ofNullable(mongo.findOne(
					Query.query(Criteria.where("token").is(call.getArgument(0))), DeviceToken.class));
			if (lookups.incrementAndGet() <= 2) {
				bothLooked.await(5, TimeUnit.SECONDS);
			}
			return found;
		}).when(devices).findByToken("fcm-race");

		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			List<Future<?>> calls = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				calls.add(pool.submit(() -> controller.register(
						new DeviceController.RegisterRequest("fcm-race", "ios", null, null, null, null))));
			}
			for (Future<?> call : calls) {
				call.get(10, TimeUnit.SECONDS);
			}
		} finally {
			pool.shutdownNow();
		}
		assertThat(devices.count()).isOne();
		assertThat(devices.findByToken("fcm-race").orElseThrow().getUserId()).isEqualTo("user-1");
	}

	@Test
	void aPhoneKeepsAtMostTwoActivities_theOldestGoes() {
		registerActivity(la(1), "ref-1");
		registerActivity(la(2), "ref-2");
		registerActivity(la(3), "ref-3");
		registerActivity(la(4), "ref-4", "fcm-of-another-phone");

		List<DeviceToken> held = devices.findByUserIdAndKindOrderByCreatedAtAsc("user-1",
				DeviceToken.Kind.LIVE_ACTIVITY_UPDATE);
		assertThat(held).extracting(DeviceToken::getToken).containsExactlyInAnyOrder(la(2), la(3), la(4));
	}

	@Test
	void aLiveActivityTokenOfAnotherAccountIsNeitherTakenNorDeleted() {
		when(currentUser.requireId()).thenReturn("user-2");
		registerActivity(ACTIVITY_TOKEN, "ref-theirs");
		when(currentUser.requireId()).thenReturn("user-1");

		assertThatThrownBy(() -> registerActivity(ACTIVITY_TOKEN, "ref-mine"))
				.isInstanceOfSatisfying(ApiException.class, ex -> {
					assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
					assertThat(ex.getMessageKey()).isEqualTo("error.device.inUse");
				});

		DeviceToken kept = devices.findByToken(ACTIVITY_TOKEN).orElseThrow();
		assertThat(kept.getUserId()).isEqualTo("user-2");
		assertThat(kept.getActivityId()).isEqualTo("ref-theirs");
	}

	@Test
	void aRotatedTokenReplacesTheOldOneAndThePersonKeepsAtMostTwenty() {
		registerActivity(la(901), "ref-same");
		registerActivity(la(902), "ref-same");
		assertThat(devices.findByToken(la(901))).isEmpty();
		assertThat(devices.findByToken(la(902))).isPresent();

		for (int i = 0; i < 25; i++) {
			registerActivity(la(i), "ref-" + i, "fcm-" + i);
		}

		List<DeviceToken> held = devices.findByUserIdAndKindOrderByCreatedAtAsc("user-1",
				DeviceToken.Kind.LIVE_ACTIVITY_UPDATE);
		assertThat(held).hasSize(DeviceController.MAX_LIVE_ACTIVITIES);
		assertThat(held).extracting(DeviceToken::getToken).contains(la(24))
				.doesNotContain(la(0), la(902));
	}

	@Test
	void expiresAtIsATtlIndex() {
		registerActivity(ACTIVITY_TOKEN, "ref-1");

		boolean ttl = false;
		for (Document index : mongo.getCollection("device_tokens").listIndexes()) {
			Document keysOf = index.get("key", Document.class);
			if (keysOf.containsKey("expiresAt")) {
				ttl = index.get("expireAfterSeconds") != null;
			}
		}
		assertThat(ttl).isTrue();
	}

	@Test
	void theEndIsSentSealedAndDeletesTheToken() {
		registerActivity(ACTIVITY_TOKEN, "ref-1");
		when(gateway.pushLiveActivity(anyString(), anyString(), any(), any(), any(), any(), any()))
				.thenReturn(GatewayService.PushResult.SENT);

		liveActivities.onTimer("user-1", null, Instant.now());

		verify(gateway, timeout(5_000)).pushLiveActivity(eq("fcm-of-the-phone"), eq(ACTIVITY_TOKEN),
				eq(GatewayService.LiveActivityEvent.END), any(SealedLiveActivityState.class), any(), eq(null), any());
		awaitGone(ACTIVITY_TOKEN);
	}

	@Test
	void liveActivityPushesRunOnTheirOwnPool_andPlainAsyncKeepsTheApplicationExecutor() {
		registerActivity(ACTIVITY_TOKEN, "ref-1");
		java.util.concurrent.atomic.AtomicReference<String> thread = new java.util.concurrent.atomic.AtomicReference<>();
		when(gateway.pushLiveActivity(anyString(), anyString(), any(), any(), any(), any(), any()))
				.thenAnswer(call -> {
					thread.set(Thread.currentThread().getName());
					return GatewayService.PushResult.SENT;
				});

		liveActivities.onTimer("user-1", null, Instant.now());

		verify(gateway, timeout(5_000)).pushLiveActivity(anyString(), anyString(), any(), any(), any(), any(), any());
		assertThat(thread.get()).startsWith("live-activity-");

		controller.register(new DeviceController.RegisterRequest("fcm-phone", "ios", null, null, null, null));
		java.util.concurrent.atomic.AtomicReference<String> pushThread = new java.util.concurrent.atomic.AtomicReference<>();
		when(gateway.push(anyString(), any(), any(), any(), any())).thenAnswer(call -> {
			pushThread.set(Thread.currentThread().getName());
			return GatewayService.PushResult.SENT;
		});
		push.sendToUser("user-1", "Title", "Body", "/issues/1");
		verify(gateway, timeout(5_000)).push(eq("fcm-phone"), any(), any(), any(), any());
		assertThat(context.containsBean("applicationTaskExecutor")).isTrue();
		assertThat(pushThread.get()).isNotNull().doesNotStartWith("live-activity-");
	}

	@Test
	void aBurstOfChangesBecomesOneLaterUpdateWithTheNewestState_andTheEndGoesAtOnce() {
		when(currentUser.requireId()).thenReturn("user-burst");
		registerActivity(ACTIVITY_TOKEN, "ref-burst");
		when(gateway.pushLiveActivity(anyString(), anyString(), any(), any(), any(), any(), any()))
				.thenReturn(GatewayService.PushResult.SENT);
		Instant base = Instant.now();

		for (int i = 0; i < 5; i++) {
			RunningTimer timer = RunningTimer.builder().id("t").userId("user-burst").startedAt(base)
					.mode(RunningTimer.Mode.COUNTDOWN).plannedMinutes(25 + i).build();
			liveActivities.onTimer("user-burst", timer, base.plusMillis(i));
		}

		// The first may go before the rest arrive; everything after it is folded
		// into one push, and the last one sent carries the newest state.
		org.mockito.ArgumentCaptor<Instant> sentAt = org.mockito.ArgumentCaptor.forClass(Instant.class);
		verify(gateway, org.mockito.Mockito.after(4_000)
				.atMost(2)).pushLiveActivity(anyString(), eq(ACTIVITY_TOKEN),
				eq(GatewayService.LiveActivityEvent.UPDATE), any(), sentAt.capture(), any(), any());
		assertThat(sentAt.getAllValues()).isNotEmpty();
		assertThat(sentAt.getAllValues().getLast()).isEqualTo(base.plusMillis(4));

		liveActivities.onTimer("user-burst", null, Instant.now());

		verify(gateway, timeout(1_000)).pushLiveActivity(anyString(), eq(ACTIVITY_TOKEN),
				eq(GatewayService.LiveActivityEvent.END), any(), any(), eq(null), any());
		awaitGone(ACTIVITY_TOKEN);
	}

	@Test
	void anUpdateKeepsTheTokenAndADeadAnswerDropsIt() {
		registerActivity(ACTIVITY_TOKEN, "ref-1");
		RunningTimer timer = RunningTimer.builder().id("t").userId("user-1").startedAt(Instant.now())
				.mode(RunningTimer.Mode.COUNTDOWN).plannedMinutes(25).description("secret").build();
		when(gateway.pushLiveActivity(anyString(), anyString(), any(), any(), any(), any(), any()))
				.thenReturn(GatewayService.PushResult.SENT);

		liveActivities.onTimer("user-1", timer, Instant.now());

		verify(gateway, timeout(5_000)).pushLiveActivity(eq("fcm-of-the-phone"), eq(ACTIVITY_TOKEN),
				eq(GatewayService.LiveActivityEvent.UPDATE), any(), any(), any(), eq(null));
		assertThat(devices.findByToken(ACTIVITY_TOKEN)).isPresent();

		when(gateway.pushLiveActivity(anyString(), anyString(), any(), any(), any(), any(), any()))
				.thenReturn(GatewayService.PushResult.DEAD);
		liveActivities.onTimer("user-1", timer, Instant.now());
		awaitGone(ACTIVITY_TOKEN);
	}

	@Test
	void deletingTheAccountDeletesEveryTokenOfEveryKind() {
		controller.register(new DeviceController.RegisterRequest("fcm-phone", "ios", null, null, null, null));
		controller.register(new DeviceController.RegisterRequest("https://wns.example/channel", "windows",
				null, null, null, null));
		registerActivity(ACTIVITY_TOKEN, "ref-1");
		when(currentUser.requireId()).thenReturn("user-2");
		controller.register(new DeviceController.RegisterRequest("fcm-other", "android", null, null, null, null));

		events.publishEvent(new UserService.UserDeletedEvent("user-1"));

		assertThat(devices.findByUserId("user-1")).isEmpty();
		assertThat(devices.findByToken("fcm-other")).isPresent();
	}

	@Test
	void unregisteringALiveActivityTokenDeletesItAndItsKey() {
		registerActivity(ACTIVITY_TOKEN, "ref-1");

		controller.unregister(new DeviceController.UnregisterRequest(ACTIVITY_TOKEN));

		assertThat(mongo.getCollection("device_tokens").countDocuments(new Document(Map.of()))).isZero();
	}

	private void awaitGone(String token) {
		long until = System.currentTimeMillis() + 5_000;
		while (devices.findByToken(token).isPresent()) {
			if (System.currentTimeMillis() > until) {
				org.junit.jupiter.api.Assertions.fail("token " + token + " was not removed within 5 s");
			}
			java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
		}
	}
}
