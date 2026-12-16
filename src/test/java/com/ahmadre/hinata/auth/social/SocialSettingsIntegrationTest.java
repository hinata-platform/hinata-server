package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.auth.AccountAdmission;
import com.ahmadre.hinata.auth.sso.SsoController;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.meta.MetaController;
import com.ahmadre.hinata.notification.ConnectAdminController;
import com.ahmadre.hinata.notification.ConnectEnrollments;
import com.ahmadre.hinata.setup.AdminSettingsController;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.Role;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The two switches for social sign-in (SPEC 6.5, 14.4): Google never without Apple, nothing on
 * without Connect, what meta offers the app, and where they stand among the ways in (HIN-175).
 */
class SocialSettingsIntegrationTest extends SocialIntegrationSupport {

	@Autowired
	AdminSettingsController adminSettings;
	@Autowired
	SettingsService settings;
	@Autowired
	AccountAdmission admission;
	@Autowired
	MetaController meta;
	@Autowired
	SsoController sso;
	@Autowired
	ConnectAdminController connectAdmin;

	@BeforeEach
	void gatedInstanceWithAnAdmin() {
		for (String collection : List.of("server_settings", "audit_log", "users")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setLocalAuthEnabled(true);
		stored.getApp().setRegistrationEnabled(false);
		stored.getApp().setRequireAdminApproval(true);
		settings.save(stored);
		signedIn(user("admin", Role.ADMIN));
	}

	private ServerSettings save(Consumer<ServerSettings.App> change) {
		ServerSettings attempt = settings.get();
		change.accept(attempt.getApp());
		return adminSettings.update(attempt);
	}

	private void stored(Boolean apple, Boolean google) {
		ServerSettings stored = settings.get();
		stored.getApp().setSocialAppleEnabled(apple);
		stored.getApp().setSocialGoogleEnabled(google);
		settings.save(stored);
	}

	private static void refusedWith(Runnable save, String code) {
		assertThatThrownBy(save::run).isInstanceOfSatisfying(ApiException.class, ex -> {
			assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
			assertThat(ex.getMessageKey()).isEqualTo(code);
		});
	}

	@Test
	void googleSwitchesAppleOnAndSaysSo() {
		ServerSettings saved = save(app -> app.setSocialGoogleEnabled(true));

		assertThat(saved.getApp().getSocialAppleEnabled()).isTrue();
		assertThat(saved.getApp().getSocialGoogleEnabled()).isTrue();
		assertThat(saved.getAppleEnabledForGoogle()).isTrue();
		assertThat(settings.get().getApp().getSocialAppleEnabled()).isTrue();
	}

	@Test
	void appleAloneIsAllowedAndSaysNothing() {
		ServerSettings saved = save(app -> app.setSocialAppleEnabled(true));

		assertThat(saved.getApp().getSocialAppleEnabled()).isTrue();
		assertThat(saved.getApp().getSocialGoogleEnabled()).isNotEqualTo(Boolean.TRUE);
		assertThat(saved.getAppleEnabledForGoogle()).isNull();
	}

	@Test
	void appleCannotGoWhileGoogleStays() {
		stored(true, true);

		refusedWith(() -> save(app -> app.setSocialAppleEnabled(false)), "error.social.appleRequiredForGoogle");
		assertThat(settings.get().getApp().getSocialAppleEnabled()).isTrue();

		ServerSettings saved = save(app -> {
			app.setSocialAppleEnabled(false);
			app.setSocialGoogleEnabled(false);
		});
		assertThat(saved.getApp().getSocialAppleEnabled()).isFalse();
		assertThat(saved.getApp().getSocialGoogleEnabled()).isFalse();
	}

	@Test
	void nothingGoesOnWithoutConnect() {
		connectSays("{\"domainVerified\":true,\"socialApple\":false,\"socialGoogle\":false}");
		refusedWith(() -> save(app -> app.setSocialAppleEnabled(true)), "error.social.connectRequired");

		connectSays("{\"domainVerified\":true,\"socialApple\":true,\"socialGoogle\":false}");
		refusedWith(() -> save(app -> app.setSocialGoogleEnabled(true)), "error.social.connectRequired");

		connectSays("{\"domainVerified\":false,\"socialApple\":true,\"socialGoogle\":true}");
		refusedWith(() -> save(app -> app.setSocialAppleEnabled(true)), "error.social.connectRequired");

		ConnectEnrollments.remove(gateway, enrollments);
		refusedWith(() -> save(app -> app.setSocialAppleEnabled(true)), "error.social.connectRequired");
		assertThat(settings.get().getApp().getSocialAppleEnabled()).isNull();
	}

	@Test
	void aSwitchThatIsOnStaysSavableWhenConnectGoes() {
		stored(true, true);
		connectSays("{}");

		ServerSettings saved = save(app -> app.setMinVersion("9.9.9"));

		assertThat(saved.getApp().getSocialAppleEnabled()).isTrue();
		assertThat(saved.getApp().getSocialGoogleEnabled()).isTrue();
	}

	@Test
	void aClientThatDoesNotKnowTheSwitchesKeepsThem() {
		stored(true, true);
		ServerSettings stored = settings.get();
		stored.getApp().setSocialAllowedDomains(List.of("example.org"));
		settings.save(stored);

		ServerSettings saved = save(app -> {
			app.setSocialAppleEnabled(null);
			app.setSocialGoogleEnabled(null);
			app.setSocialAllowedDomains(null);
		});

		assertThat(saved.getApp().getSocialAppleEnabled()).isTrue();
		assertThat(saved.getApp().getSocialGoogleEnabled()).isTrue();
		assertThat(saved.getApp().getSocialAllowedDomains()).containsExactly("example.org");
	}

	@Test
	void domainsAreStoredPlain() {
		ServerSettings saved = save(app -> {
			app.setSocialAppleEnabled(true);
			app.setSocialAllowedDomains(List.of(" @Example.ORG ", "", "example.org", "team.example.net"));
		});

		assertThat(saved.getApp().getSocialAllowedDomains()).containsExactly("example.org", "team.example.net");
	}

	@Test
	void theAdminAreaReadsTheSwitchesAndWhatConnectOffers() {
		ServerSettings read = adminSettings.get();
		assertThat(read.getApp().getSocialAppleEnabled()).isFalse();
		assertThat(read.getApp().getSocialGoogleEnabled()).isFalse();
		assertThat(read.getApp().getSocialAllowedDomains()).isEmpty();
		assertThat(read.getApp().getSocialConnectProviders()).containsExactly("apple", "google");

		connectSays("{}");
		assertThat(adminSettings.get().getApp().getSocialConnectProviders()).isEmpty();
	}

	@Test
	void metaOffersWhatIsOnAndWhatConnectOffers() {
		assertThat(meta.meta().socialSignIn()).isEqualTo(new MetaController.SocialSignIn(false, List.of()));

		stored(true, null);
		assertThat(meta.meta().socialSignIn()).isEqualTo(new MetaController.SocialSignIn(true, List.of("apple")));

		stored(true, true);
		assertThat(meta.meta().socialSignIn().providers()).containsExactly("apple", "google");

		connectSays("{\"domainVerified\":true,\"socialApple\":true,\"socialGoogle\":false}");
		assertThat(meta.meta().socialSignIn().providers()).containsExactly("apple");

		connectSays("{}");
		assertThat(meta.meta().socialSignIn()).isEqualTo(new MetaController.SocialSignIn(false, List.of()));

		// Disconnected from Connect: nothing is offered, whatever Connect said before.
		connectSays(STATUS_BOTH);
		ConnectEnrollments.remove(gateway, enrollments);
		socialGateway.refresh();
		assertThat(meta.meta().socialSignIn()).isEqualTo(new MetaController.SocialSignIn(false, List.of()));
	}

	@Test
	void googleIsNeverOfferedAlone() {
		connectSays(STATUS_BOTH);
		stored(false, true);

		assertThat(meta.meta().socialSignIn()).isEqualTo(new MetaController.SocialSignIn(false, List.of()));
	}

	@Test
	void theSsoListNeverNamesApple() {
		stored(true, true);

		assertThat(sso.providers()).extracting(provider -> provider.id()).doesNotContain("apple", "google");
	}

	@Test
	void socialIsAnOpenWayOnlyWithTheGateOffAndNoDomains() {
		stored(true, true);
		assertThat(admission.openWays()).extracting(AccountAdmission.OpenWay::way).doesNotContain(AccountAdmission.SOCIAL);

		ServerSettings stored = settings.get();
		stored.getApp().setRequireAdminApproval(false);
		settings.save(stored);
		assertThat(admission.openWays()).extracting(AccountAdmission.OpenWay::way).contains(AccountAdmission.SOCIAL);

		stored.getApp().setSocialAllowedDomains(List.of("example.org"));
		settings.save(stored);
		assertThat(admission.openWays()).extracting(AccountAdmission.OpenWay::way).doesNotContain(AccountAdmission.SOCIAL);
	}

	@Test
	void switchingOnWithTheGateOffTakesAConfirmation() {
		ServerSettings stored = settings.get();
		stored.getApp().setRequireAdminApproval(false);
		settings.save(stored);

		assertThatThrownBy(() -> save(app -> app.setSocialAppleEnabled(true)))
				.isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getDetails())
						.containsEntry("code", "error.moderation.openAccessUnconfirmed")
						.containsEntry("ways", AccountAdmission.SOCIAL));
	}

	@Test
	void theFirstSignInWaitsAtTheGateAndOutsideTheDomains() {
		stored(true, true);
		assertThat(admission.firstSocialSignInWaits("google", "example.org")).isTrue();
		assertThat(admission.firstSocialSignInWaits("apple", null)).isTrue();

		ServerSettings stored = settings.get();
		stored.getApp().setRequireAdminApproval(false);
		settings.save(stored);
		assertThat(admission.firstSocialSignInWaits("google", null)).as("no domains").isFalse();
		assertThat(admission.firstSocialSignInWaits("apple", null)).isFalse();

		stored.getApp().setSocialAllowedDomains(List.of("example.org"));
		settings.save(stored);
		assertThat(admission.firstSocialSignInWaits("google", "example.org")).isFalse();
		assertThat(admission.firstSocialSignInWaits("google", null)).as("hd decides").isTrue();
		assertThat(admission.firstSocialSignInWaits("google", "elsewhere.example")).isTrue();
		assertThat(admission.firstSocialSignInWaits("apple", null)).as("Apple never matches").isTrue();
		assertThat(admission.firstSocialSignInWaits("kerberos", "example.org")).isTrue();
	}

	@Test
	void theConnectPageAsksConnectAgain() {
		CONNECT.answer("/register/status", 200, "{}");
		assertThat(socialGateway.status().apple()).as("still the earlier answer").isTrue();

		connectAdmin.status();

		assertThat(socialGateway.status()).isEqualTo(SocialGateway.Status.NONE);
	}
}
