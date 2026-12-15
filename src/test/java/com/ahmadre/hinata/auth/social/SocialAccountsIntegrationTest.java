package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.auth.PasswordResetService;
import com.ahmadre.hinata.auth.SignInRefusal;
import com.ahmadre.hinata.auth.SignInRefusedException;
import com.ahmadre.hinata.auth.sso.SsoProfileMapper.SsoProfile;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.SocialAccounts;
import com.ahmadre.hinata.user.SsoAccounts;
import com.ahmadre.hinata.user.SsoIdentity;
import com.ahmadre.hinata.user.SsoLink;
import com.ahmadre.hinata.user.Suspension;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Which account a sign-in with Apple or Google enters (SPEC 6.5): the one bound to the subject,
 * the invitation it was started from, or a new one. The address never decides.
 */
class SocialAccountsIntegrationTest extends SocialIntegrationSupport {

	private static final String APPLE_ISSUER = "https://appleid.apple.com";
	private static final String GOOGLE_ISSUER = "https://accounts.google.com";

	@Autowired
	SocialAccounts accounts;
	@Autowired
	SettingsService settings;
	@Autowired
	UserRepository users;
	@Autowired
	SsoAccounts ssoAccounts;
	@Autowired
	PasswordResetService passwordReset;

	@BeforeEach
	void openInstance() {
		for (String collection : List.of("server_settings", "audit_log", "users")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		ServerSettings stored = new ServerSettings();
		stored.setSetupCompleted(true);
		stored.getApp().setLocalAuthEnabled(true);
		stored.getApp().setRequireAdminApproval(false);
		stored.getApp().setSocialAppleEnabled(true);
		stored.getApp().setSocialGoogleEnabled(true);
		settings.save(stored);
	}

	@AfterEach
	void defaultLocale() {
		LocaleContextHolder.resetLocaleContext();
	}

	private static SocialProfile apple(String subject, String email, String name) {
		return new SocialProfile("apple", APPLE_ISSUER, subject, email, true,
				email != null && email.endsWith("@privaterelay.appleid.com"), name, null, "v1.sealed",
				"com.ahmadre.hinata");
	}

	private static SocialProfile google(String subject, String email, boolean verified, String hostedDomain) {
		return new SocialProfile("google", GOOGLE_ISSUER, subject, email, verified, false, "Kim Google",
				hostedDomain, null, null);
	}

	private User reload(User user) {
		return users.findById(user.getId()).orElseThrow();
	}

	private static void refused(Runnable signIn, SignInRefusal refusal) {
		assertThatThrownBy(signIn::run).isInstanceOfSatisfying(SignInRefusedException.class,
				ex -> assertThat(ex.refusal()).isEqualTo(refusal));
	}

	@Test
	void aNewPersonGetsAMemberAccountWithoutPassword() {
		User created = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada Lovelace"), null);

		assertThat(created.getRoles()).containsExactly(Role.MEMBER);
		assertThat(created.getOrigin()).isEqualTo(User.Origin.LOCAL);
		assertThat(created.hasPassword()).isFalse();
		assertThat(created.isEmailVerified()).isTrue();
		assertThat(created.getDisplayName()).isEqualTo("Ada Lovelace");
		assertThat(created.getEmail()).isEqualTo("ada@example.org");
		assertThat(reload(created).getSocialLinks()).singleElement().satisfies(link -> {
			assertThat(link.provider()).isEqualTo("apple");
			assertThat(link.issuer()).isEqualTo(APPLE_ISSUER);
			assertThat(link.subject()).isEqualTo("pw-ada");
		});
		assertThat(reload(created).hasSocialLink("apple")).isTrue();
		assertThat(reload(created).hasSocialLink("google")).isFalse();
	}

	@Test
	void theSubjectFindsItsAccountAgain() {
		User created = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);

		// Apple sends the name only the first time, and the address may have changed since.
		User again = accounts.signIn(apple("pw-ada", "other@example.org", null), null);

		assertThat(again.getId()).isEqualTo(created.getId());
		assertThat(users.count()).isEqualTo(1);
	}

	@Test
	void theSubjectIsLookedUpThroughItsIndex() {
		accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);

		Document plan = mongo.getCollection("users")
				.find(Document.parse("{ 'socialLinks.subject': 'pw-ada', "
						+ "'socialLinks': { $elemMatch: { 'provider': 'apple', 'subject': 'pw-ada' } } }"))
				.explain();

		assertThat(plan.toJson()).contains("\"IXSCAN\"").contains("\"indexName\": \"social_link\"")
				.doesNotContain("\"COLLSCAN\"");
		assertThat(users.findBySocialLink("apple", "pw-ada")).isPresent();
		assertThat(users.findBySocialLink("google", "pw-ada")).isEmpty();
	}

	@Test
	void anAccountThatCameInWithAppleCanAskForAPassword() {
		User ada = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);
		assertThat(ada.getPasswordHash()).isNull();

		passwordReset.requestByEmail("ada@example.org");

		User reloaded = users.findById(ada.getId()).orElseThrow();
		assertThat(reloaded.getPasswordResetTokenHash()).isNotNull();
		assertThat(reloaded.getPasswordResetExpiresAt()).isAfter(Instant.now());
	}

	@Test
	void aMovedAddressWaitsAWeekBeforeItCanSetAPassword() {
		User ada = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);
		ada.setEmailChangedAt(Instant.now().minusSeconds(3600));
		mongo.save(ada);

		passwordReset.requestByEmail("ada@example.org");

		assertThat(users.findById(ada.getId()).orElseThrow().getPasswordResetTokenHash()).isNull();
	}

	@Test
	void anAccountWithNeitherPasswordNorLinkIsSentNothing() {
		User ada = mongo.save(User.builder().username("ada").email("ada@example.org").displayName("Ada")
				.emailVerified(true).roles(Set.of(Role.MEMBER)).build());

		passwordReset.requestByEmail("ada@example.org");

		assertThat(users.findById(ada.getId()).orElseThrow().getPasswordResetTokenHash()).isNull();
	}

	@Test
	void theAddressOfAnExistingAccountNeverDecides() {
		User local = user("kim");

		refused(() -> accounts.signIn(google("g-kim", "kim@example.org", true, null), null),
				SignInRefusal.SSO_ACCOUNT_NOT_LINKED);
		assertThat(reload(local).getSocialLinks()).isEmpty();

		// Not even with local sign-in off, where an SSO sign-in may bind by address.
		ServerSettings stored = settings.get();
		stored.getApp().setLocalAuthEnabled(false);
		settings.save(stored);
		refused(() -> accounts.signIn(apple("pw-kim", "KIM@example.org", null), null),
				SignInRefusal.SSO_ACCOUNT_NOT_LINKED);
		assertThat(reload(local).getSocialLinks()).isEmpty();
		assertThat(users.count()).isEqualTo(1);
	}

	@Test
	void anAccountBoundToOneSubjectIsNotEnteredByAnother() {
		accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);

		refused(() -> accounts.signIn(google("g-ada", "ada@example.org", true, null), null),
				SignInRefusal.SSO_ACCOUNT_NOT_LINKED);
	}

	@Test
	void googleWithAnUnconfirmedAddressCreatesNothing() {
		refused(() -> accounts.signIn(google("g-kim", "kim@example.org", false, null), null),
				SignInRefusal.SSO_EMAIL_NOT_VERIFIED);
		assertThat(users.count()).isZero();
	}

	@Test
	void noAddressCreatesNothing() {
		refused(() -> accounts.signIn(apple("pw-x", null, null), null), SignInRefusal.SSO_NO_EMAIL);
		assertThat(users.count()).isZero();
	}

	@Test
	void withoutANameTheAddressNamesThePerson() {
		LocaleContextHolder.setLocale(Locale.GERMAN);

		User kim = accounts.signIn(new SocialProfile("google", GOOGLE_ISSUER, "g-kim", "kim.k@example.org", true,
				false, null, null, null, null), null);
		User relay = accounts.signIn(apple("pw-r", "x7c2@privaterelay.appleid.com", null), null);

		assertThat(kim.getDisplayName()).isEqualTo("kim.k");
		assertThat(relay.getDisplayName()).isEqualTo("Apple-Nutzer");
	}

	@Test
	void anInvitationIsCompletedAndBound() {
		User invited = mongo.save(User.builder().email("neu@example.org").username("neu").displayName("Neu")
				.origin(User.Origin.LOCAL).active(false).emailVerified(false).invitedAt(Instant.now())
				.inviteTokenHash("hash").inviteExpiresAt(Instant.now().plusSeconds(3600)).build());

		// Apple hides the address: the invitation link proved the one Hinata has.
		User joined = accounts.signIn(apple("pw-neu", "q9@privaterelay.appleid.com", null), invited);

		assertThat(joined.getId()).isEqualTo(invited.getId());
		User stored = reload(invited);
		assertThat(stored.isActive()).isTrue();
		assertThat(stored.getJoinedAt()).isNotNull();
		assertThat(stored.getInviteTokenHash()).isNull();
		assertThat(stored.getEmail()).isEqualTo("neu@example.org");
		assertThat(stored.hasSocialLink("apple")).isTrue();
		assertThat(mongo.find(Query.query(Criteria.where("action").is(AuditAction.SOCIAL_LINKED)), AuditLog.class))
				.singleElement()
				.satisfies(entry -> assertThat(entry.getMetadata()).containsEntry("invitation", "accepted"));
	}

	@Test
	void atTheGateTheNewAccountWaits() {
		ServerSettings stored = settings.get();
		stored.getApp().setRequireAdminApproval(true);
		settings.save(stored);

		refused(() -> accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null), SignInRefusal.PENDING_APPROVAL);
		User waiting = users.findByEmailIgnoreCase("ada@example.org").orElseThrow();
		assertThat(waiting.isAwaitingApproval()).isTrue();
		assertThat(waiting.isActive()).isFalse();

		refused(() -> accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null), SignInRefusal.PENDING_APPROVAL);
		assertThat(users.count()).isEqualTo(1);
	}

	@Test
	void outsideTheDomainsGoogleWaitsByItsHostedDomain() {
		ServerSettings stored = settings.get();
		stored.getApp().setSocialAllowedDomains(List.of("example.org"));
		settings.save(stored);

		assertThat(accounts.signIn(google("g-in", "in@example.org", true, "example.org"), null).isActive()).isTrue();
		refused(() -> accounts.signIn(google("g-out", "out@example.org", true, null), null),
				SignInRefusal.PENDING_APPROVAL);
	}

	@Test
	void aDeactivatedAccountStaysOut() {
		User created = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);
		mongo.updateFirst(Query.query(Criteria.where("_id").is(created.getId())), Update.update("active", false),
				User.class);

		refused(() -> accounts.signIn(apple("pw-ada", "ada@example.org", null), null),
				SignInRefusal.ACCOUNT_DEACTIVATED);
	}

	@Test
	void aSuspendedAccountStaysOut() {
		User created = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);
		created.setActive(false);
		created.setSuspension(new Suspension(Instant.now().plusSeconds(3600), "c1", "m1", Instant.now()));
		mongo.save(created);

		refused(() -> accounts.signIn(apple("pw-ada", "ada@example.org", null), null),
				SignInRefusal.ACCOUNT_SUSPENDED);
	}

	@Test
	void anAccountStoredBeforeReadsAsBefore() {
		mongo.getCollection("users").insertOne(new Document("_id", "old").append("username", "old")
				.append("email", "old@example.org").append("displayName", "Old").append("passwordHash", "$argon2id$x")
				.append("active", true)
				.append("emailVerified", true).append("awaitingApproval", false).append("totpEnabled", false));

		User old = users.findById("old").orElseThrow();

		assertThat(old.getSocialLinks()).isEmpty();
		assertThat(old.hasPassword()).isTrue();
		assertThat(old.hasSocialLink("apple")).isFalse();
	}

	@Test
	void oneSubjectBindsOneAccount() {
		accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);
		User other = user("other");

		assertThatThrownBy(() -> mongo.updateFirst(Query.query(Criteria.where("_id").is(other.getId())),
				new Update().push("socialLinks", new SsoLink("apple", APPLE_ISSUER, "pw-ada", Instant.now())),
				User.class)).isInstanceOf(DuplicateKeyException.class);
		assertThat(users.findBySocialLink("apple", "pw-ada")).isPresent();
		assertThat(Set.of(users.findBySocialLink("apple", "pw-ada").orElseThrow().getEmail()))
				.containsExactly("ada@example.org");
	}

	@Test
	void anSsoSignInNeverBindsAnAppleAccountByItsAddress() {
		User created = accounts.signIn(apple("pw-ada", "ada@example.org", "Ada"), null);
		ServerSettings stored = settings.get();
		stored.getApp().setLocalAuthEnabled(false);
		settings.save(stored);

		refused(() -> ssoAccounts.signIn(new SsoIdentity("oidc", "https://idp.example.org", "idp-ada"),
				new SsoProfile("ada@example.org", "Ada", null, true), User.Origin.OIDC, false),
				SignInRefusal.SSO_ACCOUNT_NOT_LINKED);
		assertThat(reload(created).getSsoLink()).isNull();
	}
}
