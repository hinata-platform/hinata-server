package com.ahmadre.hinata.setup;

import com.ahmadre.openfle.mongodb.EncryptedField;
import com.ahmadre.hinata.common.ApprovalPeriodConsistent;
import com.ahmadre.hinata.common.HttpsUrl;
import com.ahmadre.hinata.common.TimePolicy;
import com.ahmadre.hinata.storage.UploadGroup;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.annotation.Transient;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Singleton document (id = "server") holding everything an administrator can
 * configure at runtime through the in-app admin area: organization branding,
 * SSO providers, e-mail ingestion and push notifications.
 */
@Data
@Document("server_settings")
public class ServerSettings {

	public static final String SINGLETON_ID = "server";

	@Id
	private String id = SINGLETON_ID;

	private boolean setupCompleted = false;

	/**
	 * Sent with a save that opens a way in without approval (HIN-175): the administrator confirmed
	 * the sentence about what that makes of the instance. Never stored, never sent back.
	 */
	@Transient
	@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
	private Boolean openAccessConfirmed;

	/**
	 * Set on the answer to a save that switched Google on without Apple: Apple came on with it,
	 * and the admin area says why. Never stored, never read from a request.
	 */
	@Transient
	@JsonProperty(access = JsonProperty.Access.READ_ONLY)
	@JsonInclude(JsonInclude.Include.NON_NULL)
	private Boolean appleEnabledForGoogle;

	/**
	 * Sent with a save that switches on flagging by the text check (HIN-176): the administrator
	 * confirmed the sentence about codetermination and the data protection impact assessment.
	 * Never stored, never sent back.
	 */
	@Transient
	@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
	private Boolean flagConfirmed;

	private String organizationName;

	/**
	 * {@code @Valid} is what makes the constraints inside {@link General} run at
	 * all: Jakarta Validation does not descend into a nested object unless the
	 * field says so, so without it {@code @LogoUrl} is declared and never
	 * evaluated — and {@code /api/v1/meta} republishes whatever was stored to
	 * every unauthenticated client.
	 */
	@Valid
	private General general = new General();
	private App app = new App();
	private Smtp smtp = new Smtp();
	/**
	 * Security policy overrides. Not initialised, for the same reason
	 * {@link #timeTracking} is not: every field means "null ⇒ the environment
	 * decides", so the only way {@link AdminSettingsController#update} can tell
	 * "the caller left this section out of its whole-document PUT" from "the
	 * caller cleared a field" is for the absent case to arrive as null. With an
	 * initialiser it arrives as a fresh all-null block instead, and the stored
	 * lockout, session lifetime and rate-limit switch are quietly replaced by the
	 * environment defaults.
	 */
	private Security security;
	private Oidc oidc = new Oidc();
	private OAuth2 oauth2 = new OAuth2();
	private Saml saml = new Saml();
	private Ldap ldap = new Ldap();
	private Kerberos kerberos = new Kerberos();
	private Cas cas = new Cas();
	private EmailIngest emailIngest = new EmailIngest();
	private GitIntegration gitIntegration = new GitIntegration();
	/** MCP overrides. Not initialised — see {@link #security} for why. */
	private Mcp mcp;
	/**
	 * Time-tracking policy overrides. Deliberately <em>not</em> initialised: an
	 * admin client that does not know this block leaves it out of its whole-document
	 * PUT, and {@link AdminSettingsController#update} can only tell "the caller
	 * omitted it, keep what is stored" from "the caller cleared it" if the absent
	 * case arrives as null.
	 */
	@Valid
	private TimeTracking timeTracking;
	/**
	 * Project-template overrides. Not initialised, for the reason
	 * {@link #timeTracking} is not: an absent block has to arrive as null so the
	 * settings PUT can tell "the caller left this section out" from "the caller
	 * cleared the switch".
	 */
	private ProjectTemplates projectTemplates;
	/**
	 * Shift-planning overrides. Not initialised, for the reason
	 * {@link #timeTracking} is not: an absent block has to arrive as null so the
	 * settings PUT can tell "the caller left this section out" from "the caller
	 * cleared the switch".
	 */
	private Shifts shifts;
	/**
	 * Moderation (HIN-26). Not initialised, for the reason {@link #timeTracking} is not:
	 * an absent block has to arrive as null so the settings PUT can tell "the caller left
	 * this section out" from "the caller cleared it".
	 */
	@Valid
	private Moderation moderation;

	/** The moderation block, or one with every default while none is stored. */
	@JsonIgnore
	public Moderation moderationOrDefault() {
		return moderation != null ? moderation : new Moderation();
	}

	/**
	 * Where the platform's holidays come from. Not initialised, for the reason
	 * {@link #timeTracking} is not.
	 */
	@Valid
	private Holidays holidays;
	private Audit audit = new Audit();

	@LastModifiedDate
	private Instant updatedAt;

	/**
	 * Implemented by every identity-provider block, so
	 * {@link com.ahmadre.hinata.auth.sso.SsoProfileMapper} can read the profile
	 * mapping of any provider through one contract. Each block ships the defaults
	 * that suit its protocol; an admin overrides them per provider in the admin
	 * area. Syntax of an attribute field: comma-separated alternatives (first
	 * non-blank wins), spaces inside one alternative join its parts.
	 */
	public interface AttributeMapping {
		String getEmailAttribute();

		String getDisplayNameAttribute();

		String getTitleAttribute();

		/**
		 * Whether the directory stays the source of truth for display name and
		 * position on <em>every</em> login. When off, an SSO profile is filled on
		 * first provisioning only (blank fields are still backfilled). Either way an
		 * attribute the IdP omits never clears a stored value.
		 */
		boolean isSyncProfileOnLogin();
	}

	/**
	 * Who a provider lets in on a first sign-in (HIN-175). With {@code requireApproval} the new
	 * account waits for an administrator, as a registration does; with allowed domains only those
	 * addresses come in straight away and every other one waits. With neither, anybody the
	 * provider knows gets an active account, which the admin area shows as an open way in.
	 */
	public interface ProviderAdmission {
		boolean isEnabled();

		Boolean getRequireApproval();

		List<String> getAllowedDomains();

		/** Whether a first sign-in creates an active account without anybody deciding. */
		@JsonIgnore
		default boolean isOpen() {
			return isEnabled() && !Boolean.TRUE.equals(getRequireApproval())
					&& (getAllowedDomains() == null || getAllowedDomains().stream().allMatch(String::isBlank));
		}
	}

	/** General organization settings. */
	@Data
	public static class General {
		/**
		 * The organization logo: either an absolute {@code http(s)} URL or the
		 * internal proxy path an upload sets (see {@link OrganizationLogoService}).
		 * {@code /api/v1/meta} publishes this value to <em>unauthenticated</em>
		 * clients, so it is constrained on write rather than trusted on read — a
		 * stored {@code javascript:} or {@code data:text/html} value would become a
		 * client-side injection the moment any surface dereferenced it directly.
		 */
		@Size(max = 2048, message = "error.logo.invalidUrl")
		@LogoUrl
		private String logoUrl;

		/**
		 * Whether the configured logo can also be drawn into e-mails and exported
		 * documents, or only shown in the app. Read-only: filled on the way out by
		 * {@link AdminSettingsController}, never stored.
		 *
		 * <p>False for a vector — no mail client renders SVG and this process has no
		 * decoder for one — and for a URL that cannot be fetched at all. The admin
		 * area says so, because otherwise the logo simply appears in some places and
		 * not others and that reads as a bug.
		 */
		@Transient
		private boolean logoUsableForDocuments;
		private String timezone = "Europe/Berlin";
		private String defaultLocale = "de";
	}

	/**
	 * App/client settings served to the Flutter app via {@code /api/v1/meta}.
	 * Admin-configurable at runtime; blank/empty values fall back to the
	 * environment-driven {@code hinata.app.*} defaults.
	 */
	@Data
	public static class App {
		/** Minimum app version; older clients are forced to update. */
		private String minVersion;
		private String privacyPolicyUrl;
		/** App Store listing the iOS app links to when an update is required. */
		private String iosStoreUrl;
		/** Play Store listing the Android app links to when an update is required. */
		private String androidStoreUrl;
		/** Mac App Store listing the macOS app links to when an update is required. */
		private String macosStoreUrl;
		/** Microsoft Store listing the Windows app links to when an update is required. */
		private String windowsStoreUrl;
		/** Where the Linux app sends a user who has to update — Flathub, a download page, … */
		private String linuxStoreUrl;
		/** Optional client feature flags (name → enabled). */
		private Map<String, Boolean> featureFlags = new LinkedHashMap<>();

		// Nullable so a missing field on an existing document falls back to the
		// env default (see AuthPolicy / MetaController) instead of defaulting false.

		/** Master switch for local email/password auth (sign-in, sign-up, reset). */
		private Boolean localAuthEnabled;

		/** Whether the public self-registration (sign-up) flow is open. */
		private Boolean registrationEnabled;

		/** Require an admin to approve verified self-registrations and first SSO sign-ins (HP-23). */
		private Boolean requireAdminApproval;

		// Social sign-in (HP-24). Null keeps what is stored on a save, and reads as off.

		/** Sign-in with Apple, offered once Connect offers it too. */
		private Boolean socialAppleEnabled;

		/** Sign-in with Google; never on without Apple (App Review 4.8), the server keeps it so. */
		private Boolean socialGoogleEnabled;

		/**
		 * With approval off for the instance: the domains whose people come in through Apple or
		 * Google without approval; empty lets everybody in. Google counts by its {@code hd} claim
		 * only, an Apple address never matches.
		 */
		@Size(max = 100)
		private List<@Size(max = 253) String> socialAllowedDomains;

		/** What Connect offers this server right now, for the admin area. Never stored. */
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		private List<String> socialConnectProviders;
	}

	/** Outbound SMTP – used for all transactional e-mails. */
	@Data
	public static class Smtp {
		private boolean enabled = false;
		private String host;
		private int port = 587;
		private boolean ssl = false;
		private boolean starttls = true;
		private String username;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.smtp.password")
		private String password;
		private String fromAddress = "hinata@localhost";
		/**
		 * From display name. Null/blank means "use the organization name" — a
		 * fresh instance should mail as the organization, not as the software it
		 * happens to run on (see SmtpMailSenderProvider.fromName()).
		 */
		private String fromName;
	}

	/**
	 * Basic security hardening knobs, admin-configurable at runtime. Nullable
	 * wrappers so an unset field falls back to the env-driven defaults — the
	 * effective value is resolved by {@link com.ahmadre.hinata.auth.SecurityPolicy}
	 * (DB override wins over env). This block is the single source of truth for the
	 * password/lockout/session/rate-limit policy: every enforcement point reads
	 * through {@code SecurityPolicy}, never a hardcoded constant.
	 */
	@Data
	public static class Security {
		/** Minimum password length; null ⇒ {@code hinata.security.password-min-length}. */
		private Integer passwordMinLength;
		/** Failed logins before a temporary block; null ⇒ {@code hinata.rate-limit.max-login-failures}. */
		private Integer maxLoginAttempts;
		/** Minutes an account stays locked; null ⇒ {@code hinata.rate-limit.login-block-minutes}. */
		private Integer lockoutMinutes;
		/** Session (refresh-token) lifetime in hours; null ⇒ {@code hinata.jwt.refresh-token-seconds}. */
		private Integer sessionLifetimeHours;
		/** Per-IP API rate limiting on/off; null ⇒ {@code hinata.rate-limit.enabled}. */
		private Boolean rateLimitEnabled;
	}

	/** OpenID Connect (e.g. Synology SSO, Keycloak, Authentik). */
	@Data
	public static class Oidc implements AttributeMapping, ProviderAdmission {
		private boolean enabled = false;
		private String displayName = "OpenID Connect";
		private String issuerUri;
		private String clientId;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.oidc.clientSecret")
		private String clientSecret;
		private String scopes = "openid,profile,email";
		// Standard OIDC claims only. Providers that ship their own (Synology's
		// "username", Authentik's "job_title") are opt-in: an admin adds the name
		// here rather than us guessing per vendor.
		private String emailAttribute = "email";
		private String displayNameAttribute = "name,preferred_username,given_name family_name,nickname";
		private String titleAttribute = "title,job_title,jobTitle,position";
		private boolean syncProfileOnLogin = true;
		/** First sign-ins wait for an administrator (HIN-175). Null: they do not. */
		private Boolean requireApproval;
		/** Domains whose addresses need no approval on a first sign-in; the rest wait. */
		@Size(max = 50)
		private List<@Size(max = 253) String> allowedDomains;
	}

	/** Plain OAuth2 provider without OIDC discovery. */
	@Data
	public static class OAuth2 implements AttributeMapping, ProviderAdmission {
		private boolean enabled = false;
		private String displayName = "OAuth 2.0";
		private String clientId;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.oauth2.clientSecret")
		private String clientSecret;
		private String authorizationUri;
		private String tokenUri;
		private String userInfoUri;
		private String userNameAttribute = "email";
		private String scopes = "profile,email";
		private String emailAttribute = "email";
		private String displayNameAttribute = "name,preferred_username,given_name family_name,nickname";
		private String titleAttribute = "title,job_title,jobTitle,position";
		private boolean syncProfileOnLogin = true;
		/** First sign-ins wait for an administrator (HIN-175). Null: they do not. */
		private Boolean requireApproval;
		/** Domains whose addresses need no approval on a first sign-in; the rest wait. */
		@Size(max = 50)
		private List<@Size(max = 253) String> allowedDomains;
	}

	@Data
	public static class Saml implements AttributeMapping, ProviderAdmission {
		private boolean enabled = false;
		private String displayName = "SAML";
		/** IdP metadata URL (preferred) – e.g. Synology SSO metadata endpoint. */
		private String idpMetadataUri;
		private String entityId;
		// Friendly names plus the X.500 OIDs assertions commonly use instead.
		private String emailAttribute = "email,mail,urn:oid:0.9.2342.19200300.100.1.3";
		private String displayNameAttribute =
				"displayName,cn,name,urn:oid:2.16.840.1.113730.3.1.241,givenName sn";
		private String titleAttribute = "title,jobTitle,urn:oid:2.5.4.12";
		private boolean syncProfileOnLogin = true;
		/** First sign-ins wait for an administrator (HIN-175). Null: they do not. */
		private Boolean requireApproval;
		/** Domains whose addresses need no approval on a first sign-in; the rest wait. */
		@Size(max = 50)
		private List<@Size(max = 253) String> allowedDomains;
	}

	@Data
	public static class Ldap implements AttributeMapping, ProviderAdmission {
		private boolean enabled = false;
		private String url; // ldap(s)://host:389
		private String baseDn;
		private String managerDn;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.ldap.managerPassword")
		private String managerPassword;
		private String userSearchBase = "ou=people";
		private String userSearchFilter = "(uid={0})";
		private String emailAttribute = "mail";
		private String displayNameAttribute = "cn,displayName,givenName sn";
		/** {@code description} carries the position in Synology/DSM directories. */
		private String titleAttribute = "title,description";
		private boolean syncProfileOnLogin = true;
		/** First sign-ins wait for an administrator (HIN-175). Null: they do not. */
		private Boolean requireApproval;
		/** Domains whose addresses need no approval on a first sign-in; the rest wait. */
		@Size(max = 50)
		private List<@Size(max = 253) String> allowedDomains;
	}

	/** Kerberos/SPNEGO – configuration only; see docs for the required keytab. */
	@Data
	public static class Kerberos {
		private boolean enabled = false;
		private String servicePrincipal;
		private String keytabLocation;
	}

	@Data
	public static class Cas {
		private boolean enabled = false;
		private String serverUrlPrefix;
		private String serviceUrl;
	}

	/** IMAP mailbox that is polled and converted into issues. */
	@Data
	public static class EmailIngest {
		private boolean enabled = false;
		private String host;
		private int port = 993;
		private boolean ssl = true;
		private String username;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.emailIngest.password")
		private String password;
		private String folder = "INBOX";
		/** Project that receives issues created from inbound mail. */
		private String defaultProjectId;
		private int pollSeconds = 60;
	}

	/**
	 * Git integration — provider OAuth-app credentials (GitHub / GitLab /
	 * Bitbucket), the public webhook base URL and the token-encryption secret.
	 * Admin-configurable at runtime; blank values fall back to the env-driven
	 * {@code hinata.git-integration.*} defaults. Client secrets and the token
	 * secret are {@code WRITE_ONLY} (accepted on input, never echoed back). The
	 * {@code *Configured} flags are derived, read-only status surfaced to the
	 * admin UI so it can show whether a provider is live or running emulated.
	 */
	@Data
	public static class GitIntegration {
		private String githubClientId;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.gitIntegration.githubClientSecret")
		private String githubClientSecret;
		private String gitlabClientId;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.gitIntegration.gitlabClientSecret")
		private String gitlabClientSecret;
		private String bitbucketClientId;
		@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
		@EncryptedField("settings.gitIntegration.bitbucketClientSecret")
		private String bitbucketClientSecret;
		/** Public base URL provider webhooks POST to (e.g. https://…/api/v1). */
		private String webhookBaseUrl;

		// ── Derived, read-only status (never persisted) ───────────────────────
		/** Effective GitHub app has both a client id and secret → real OAuth. */
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		private boolean githubConfigured;
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		private boolean gitlabConfigured;
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		private boolean bitbucketConfigured;
		/**
		 * Always {@code true}: Git secrets are protected by the field encryption and need no
		 * secret of their own. Kept for app versions that still show the former token secret.
		 */
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		private boolean tokenSecretConfigured = true;
	}

	/**
	 * MCP (Model Context Protocol) server overrides. Nullable wrapper types so a
	 * blank/unset field falls back to the env-driven {@code hinata.mcp.*} defaults
	 * (see {@link com.ahmadre.hinata.mcp.McpSettings}). {@code enabled} gates the
	 * {@code /mcp} transport, the PAT UI feature flag and the exposed tools.
	 */
	@Data
	public static class Mcp {
		/** Master switch override; null ⇒ use the env default. */
		private Boolean enabled;
		/** Max active Personal Access Tokens per user override; null ⇒ env default. */
		private Integer maxPatsPerUser;
	}

	/**
	 * Time-tracking policy overrides. Every field is a nullable wrapper: null
	 * means "no opinion here — use the environment default", exactly the pattern
	 * {@link App#localAuthEnabled} follows. That is what makes a
	 * {@code server_settings} document written before this block existed fall
	 * back to the configured defaults rather than to {@code false} for
	 * everything, and it is what "Use the environment default" writes when an
	 * admin clears a field.
	 *
	 * <p>The effective values are resolved by
	 * {@code timetracking.TimeTrackingSettings}, which caches them; nothing reads
	 * this block directly to decide anything.
	 *
	 * <p>The policies that could be turned on a person rather than on the work
	 * default to off in the environment (§ 87 Abs. 1 Nr. 6 BetrVG — a facility
	 * suited to monitoring conduct or performance is co-determined before it
	 * runs), and the admin area says so next to each switch.
	 */
	@Data
	public static class TimeTracking {

		/** Master switch for the extended module; null ⇒ {@code hinata.time-tracking.advanced-enabled}. */
		private Boolean advancedEnabled;

		/**
		 * Switch for absence management 2.0 — types, entitlements, balances,
		 * requests; null ⇒ {@code hinata.time-tracking.absence-management-enabled}.
		 *
		 * <p>Its own switch rather than a corner of {@link #advancedEnabled},
		 * because it is its own module: it brings routes, navigation, admin
		 * screens and notifications that an instance recording project time has
		 * no use for. It sits in this block all the same — it is resolved with
		 * the rest of the time-tracking policy, and a second settings block
		 * would be a second place to look.
		 *
		 * <p>Switching it back off keeps every type, entitlement, booking and
		 * request; absences themselves live in {@code time_off} either way and
		 * go on shaping capacity. The module simply stops existing for clients.
		 */
		private Boolean absenceManagementEnabled;

		/**
		 * Who keeps absence types, entitlements and balances for everybody — the
		 * people an operator names for it; null or empty ⇒ administrators only.
		 *
		 * <p>Named rather than derived from a role, because this is the one place
		 * in the module where somebody sees another person's sick days as sick
		 * days (Art. 9 DSGVO). "Every administrator" is a wider circle than most
		 * operators want for that, and "every lead" would be wider still —
		 * whoever creates a project leads it. So the circle is written down, and
		 * an empty list keeps the conservative default rather than opening it up.
		 *
		 * <p>Administrators keep the right regardless: they can add themselves to
		 * this list in one save, so pretending otherwise would only hide who can
		 * see what.
		 */
		@Size(max = TimePolicy.ABSENCE_MANAGERS_MAX, message = "error.timeOff.managersTooMany")
		private List<String> absenceManagers;

		/**
		 * How much of other people's absences the team calendar shows (HIN-118);
		 * null ⇒ {@code hinata.time-tracking.absence-calendar-visibility}, which
		 * defaults to {@code OFF}. Only in force while absence management is.
		 */
		private TimePolicy.AbsenceCalendar absenceCalendarVisibility;

		/** Which fields an entry must carry; null fields ⇒ env defaults. */
		@Valid
		private RequiredFields requiredFields;

		/** Entries <em>before</em> this day are frozen — the day itself stays open; null ⇒ env default. */
		private LocalDate lockBefore;

		/**
		 * Spans reopened inside the freeze, each with a reason and an actor.
		 *
		 * <p>The lock date is an archiving tool: "the books up to here are closed".
		 * Without this the only way back was to clear the date altogether, which
		 * reopens <em>everything</em> after it for one correction — and a freeze
		 * with no proportionate way out collides with Art. 16 DSGVO, because
		 * working time is personal data and inaccurate personal data has to be
		 * correctable without undue delay.
		 *
		 * <p>No environment default, unlike every other field in this block, and
		 * that is deliberate rather than an omission: an exception records who
		 * opened it and when, and a variable in a deployment file cannot answer
		 * either question. It is created through
		 * {@code POST /api/v1/time/lock-exceptions} and audited.
		 */
		@Valid
		@Size(max = TimePolicy.LOCK_EXCEPTIONS_MAX, message = "error.time.lockExceptionsTooMany")
		private List<LockException> lockExceptions;

		/** Rounding of reported durations; null ⇒ env default. */
		@Valid
		private Rounding rounding;

		/** Only administrator-defined tags may be used; null ⇒ env default. */
		private Boolean limitTagAccess;

		/** What {@code billable} becomes when an entry does not say; null ⇒ env default. */
		private Boolean defaultBillable;

		/** Rates, costs and invoices; null ⇒ env default. */
		private Boolean billingEnabled;

		/** ISO-4217 code for billing figures; null/blank ⇒ env default. */
		// Length alone would accept "x", "12" and "<b>", while the message
		// promises an ISO code — and the code travels into every money figure a
		// later stage formats, including the spreadsheet exports. Blank is still
		// allowed: it is how the field says "no opinion".
		@Pattern(regexp = "^$|^[A-Z]{3}$", message = "error.timeTracking.currencyInvalid")
		@Size(max = 3, message = "error.timeTracking.currencyInvalid")
		private String currency;

		/** Whether a lead sees member entries with the person attached; null ⇒ env default. */
		private Boolean leadsSeeMemberEntries;

		/** Timesheet submission and approval; null ⇒ env default. */
		private Boolean approvalsEnabled;

		/** The submission rhythm; null fields ⇒ env defaults, and nothing configured ⇒ monthly. */
		@Valid
		private ApprovalPeriod approvalPeriod;

		/** Workload reports (booked against capacity); null ⇒ env default. */
		private Boolean workloadReportsEnabled;

		/**
		 * The report "absences and balances" (HIN-119); null ⇒ env default, which is off. Only in
		 * force while absence management is.
		 */
		private Boolean absenceReportsEnabled;

		/**
		 * The absence rate per person in that report, for keepers only; null ⇒ env default, which
		 * is off. A share of days away is conduct data and, with sickness in it, health data — its
		 * own co-determined decision rather than a column that comes with the report.
		 */
		private Boolean absenceRateEnabled;

		/** How long sick details, closed requests and the leave journal are kept; null ⇒ env. */
		@Valid
		private TimeOffRetention timeOffRetention;

		/** When people are told that leave is about to lapse; null fields ⇒ env defaults. */
		@Valid
		private ExpiryNotice expiryNotice;

		/** Budget and estimate alerts to leads; null ⇒ env default. */
		private Boolean alertsEnabled;

		/** Personal target reminders; null ⇒ env default. */
		private Boolean targetRemindersEnabled;

		/** Working-hours-act self-hints; null ⇒ env default. */
		private Boolean arbzgHintsEnabled;

		/** How long entries and their free text are kept; null ⇒ env default. */
		@Valid
		private Retention retention;

		/**
		 * The privacy notice shown before the module is first used (stage 8
		 * displays it). Capped because it is free text an admin types once and
		 * every client then downloads with the settings.
		 */
		@Size(max = 20000, message = "error.timeTracking.privacyNoticeTooLong")
		private String privacyNotice;

		/** How many days back a day may be recorded; null ⇒ env default (365). */
		@Min(value = 1, message = "error.timeTracking.maxDaysBackInvalid")
		@Max(value = TimePolicy.MAX_DAYS_BACK_CEILING, message = "error.timeTracking.maxDaysBackInvalid")
		private Integer maxDaysBack;

		/**
		 * After how many days an entry carries a "recorded late" hint for its owner;
		 * null ⇒ env default, which is no hint. {@code 0} is how the admin area says
		 * "off" over an environment that set one — a stored null could not.
		 */
		@Min(value = 0, message = "error.timeTracking.lateEntryHintDaysInvalid")
		@Max(value = TimePolicy.LATE_ENTRY_HINT_MAX_DAYS,
				message = "error.timeTracking.lateEntryHintDaysInvalid")
		private Integer lateEntryHintDays;

		/**
		 * A daily and a weekly target the reminders settings offer a person to take
		 * over (HIN-92); null ⇒ env default, {@code 0} ⇒ no suggestion. Only ever a
		 * suggestion: a target is the person's own, and nothing applies this one to
		 * anybody who did not pick it.
		 */
		@Min(value = 0, message = "error.timeTracking.suggestedTargetInvalid")
		@Max(value = TimePolicy.MAX_DAILY_TARGET_MINUTES, message = "error.timeTracking.suggestedTargetInvalid")
		private Integer suggestedDailyTargetMinutes;

		@Min(value = 0, message = "error.timeTracking.suggestedTargetInvalid")
		@Max(value = TimePolicy.MAX_WEEKLY_TARGET_MINUTES, message = "error.timeTracking.suggestedTargetInvalid")
		private Integer suggestedWeeklyTargetMinutes;

		/** Subscribing to external calendars; null ⇒ env default. */
		private Boolean icsImportEnabled;

		/**
		 * What is actually in force right now — every field resolved, nothing
		 * null except where null is itself the answer (no lock date, no anchor).
		 *
		 * <p>Read-only and never stored, the way {@code GitIntegration}'s
		 * {@code githubConfigured} is: the admin area needs to <em>show</em> the
		 * effective value, and the obvious way to do that — filling the stored
		 * fields in before sending them — would be a trap. The client hands the
		 * whole document back on save, so the first admin who opened this page
		 * and pressed save would have written every environment default into the
		 * database as an explicit override. The instance would then be deaf to
		 * its own {@code HINATA_TIME_TRACKING_*} variables forever, and "use the
		 * environment default" in the UI would be a button that undoes itself on
		 * the next read.
		 *
		 * <p>That matters most for the one policy that has to be able to go back:
		 * an operator who disables the module fleet-wide after a works-council
		 * objection needs every instance to follow, including the ones an admin
		 * once visited.
		 *
		 * <p>Filled by the module itself ({@code timetracking}), because it owns
		 * the resolution; {@code setup} must not reach into it.
		 */
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		// Omitted when absent, so the view inside the view does not serialize its
		// own empty "effective": null — the block is a TimeTracking like any
		// other, and only the outer one ever carries a resolution.
		@JsonInclude(JsonInclude.Include.NON_NULL)
		private TimeTracking effective;

		/**
		 * One reopened span inside the freeze.
		 *
		 * <p>{@code note} is not optional, and is the reason the whole feature is
		 * defensible: an exception without a stated purpose is indistinguishable
		 * from somebody quietly editing a closed month. {@code by} and {@code at}
		 * are stamped by the server, never read from the request — a client that
		 * could name the author of an audit trail entry is not an audit trail.
		 */
		@Data
		public static class LockException {

			/**
			 * Stable id so one exception can be removed without matching on dates.
			 *
			 * <p>A server-minted UUID. Held to that shape because it travels back as a
			 * path segment on the DELETE, and a value that is not one would mean the
			 * segment is no longer what the route assumes.
			 */
			@Pattern(regexp = "^[0-9a-fA-F-]{36}$", message = "error.time.lockExceptionInvalid")
			private String id;

			/** First day reopened, inclusive. */
			@NotNull(message = "error.time.lockExceptionInvalid")
			private LocalDate from;

			/** Last day reopened, inclusive. */
			@NotNull(message = "error.time.lockExceptionInvalid")
			private LocalDate to;

			/** Why this span was opened. Required, and kept in the audit record. */
			@NotBlank(message = "error.time.lockExceptionNoteRequired")
			@Size(max = TimePolicy.LOCK_NOTE_MAX, message = "error.time.noteTooLong")
			private String note;

			/**
			 * Who opened it — an administrator's user id, stamped by the server.
			 *
			 * <p>Read-only on the wire, and the whole list is carried forward
			 * unchanged by the settings PUT ({@code AdminSettingsController}): an
			 * audit trail whose author a client can name is not an audit trail.
			 */
			@JsonProperty(access = JsonProperty.Access.READ_ONLY)
			private String by;

			/** When it was opened, stamped by the server. Read-only on the wire. */
			@JsonProperty(access = JsonProperty.Access.READ_ONLY)
			private Instant at;
		}

		/** Per-field overrides for the required-field policy. */
		@Data
		public static class RequiredFields {
			private Boolean project;
			private Boolean issue;
			private Boolean description;
			private Boolean tag;
		}

		/** Rounding override — a reporting parameter, never a rewrite of the entry. */
		@Data
		public static class Rounding {
			private TimePolicy.Rounding mode;
			@Min(value = 1, message = "error.timeTracking.roundingIncrementInvalid")
			@Max(value = 60, message = "error.timeTracking.roundingIncrementInvalid")
			private Integer increment;
		}

		/**
		 * The submission rhythm override. Validated as a whole: {@code days}
		 * belongs to CUSTOM_DAYS and nothing else, and BIWEEKLY/CUSTOM_DAYS need
		 * an anchor to count from. Absent altogether ⇒ the env default, which is
		 * monthly out of the box.
		 */
		@Data
		@ApprovalPeriodConsistent
		public static class ApprovalPeriod implements ApprovalPeriodConsistent.Period {
			private TimePolicy.ApprovalPeriod type;
			private DayOfWeek weekStartsOn;
			private LocalDate anchorDate;
			// 92 rather than a year: a submission covers at most 92 days (the
			// longest calendar quarter), so a rhythm longer than that would cut
			// periods nobody could ever hand in.
			@Min(value = 1, message = "error.timeTracking.approvalPeriodInvalid")
			@Max(value = TimePolicy.PERIOD_MAX_DAYS, message = "error.timeTracking.approvalPeriodInvalid")
			private Integer days;
		}

		/**
		 * Retention in months from the entry's day; {@code 0} keeps data
		 * indefinitely. {@code descriptionPurgeMonths} empties the free text on a
		 * <em>deleted</em> user's entries only; {@code entryPurgeMonths} removes
		 * entries outright, for everyone. See
		 * {@code HinataProperties.TimeTracking.Retention} for why they differ.
		 */
		@Data
		public static class Retention {
			@Min(value = 0, message = "error.timeTracking.retentionInvalid")
			@Max(value = TimePolicy.RETENTION_MAX_MONTHS,
					message = "error.timeTracking.retentionInvalid")
			private Integer descriptionPurgeMonths;
			@Min(value = 0, message = "error.timeTracking.retentionInvalid")
			@Max(value = TimePolicy.RETENTION_MAX_MONTHS,
					message = "error.timeTracking.retentionInvalid")
			private Integer entryPurgeMonths;

			/** Never (0) or at least two years; see {@link TimePolicy#ENTRY_RETENTION_MIN_MONTHS}. */
			@AssertTrue(message = "error.timeTracking.entryRetentionTooShort")
			@JsonIgnore
			public boolean isEntryPurgeLongEnough() {
				return entryPurgeMonths == null || entryPurgeMonths == 0
						|| entryPurgeMonths >= TimePolicy.ENTRY_RETENTION_MIN_MONTHS;
			}
		}

		/**
		 * How long the absence records that are not evidence are kept (HIN-119). {@code 0} keeps
		 * them. Approved absences and the notices behind a lapse are evidence and are never
		 * purged by this.
		 */
		@Data
		public static class TimeOffRetention {
			@Min(value = 0, message = "error.timeTracking.retentionInvalid")
			@Max(value = TimePolicy.RETENTION_MAX_MONTHS,
					message = "error.timeTracking.retentionInvalid")
			private Integer sickDetailPurgeMonths;
			@Min(value = 0, message = "error.timeTracking.retentionInvalid")
			@Max(value = TimePolicy.RETENTION_MAX_MONTHS,
					message = "error.timeTracking.retentionInvalid")
			private Integer requestPurgeMonths;
			@Min(value = 0, message = "error.timeTracking.retentionInvalid")
			@Max(value = TimePolicy.LEDGER_RETENTION_MAX_YEARS,
					message = "error.timeTracking.retentionInvalid")
			private Integer ledgerPurgeYears;

			/** Never (0) or at least three years; see {@link TimePolicy#LEDGER_RETENTION_MIN_YEARS}. */
			@AssertTrue(message = "error.timeTracking.ledgerRetentionTooShort")
			@JsonIgnore
			public boolean isLedgerPurgeLongEnough() {
				return ledgerPurgeYears == null || ledgerPurgeYears == 0
						|| ledgerPurgeYears >= TimePolicy.LEDGER_RETENTION_MIN_YEARS;
			}
		}

		/**
		 * The two moments people are told about leave that is about to lapse: once a year on a
		 * fixed day, and a number of weeks before the lapse itself (HIN-119).
		 */
		@Data
		public static class ExpiryNotice {
			@Min(value = 1, message = "error.timeTracking.expiryNoticeInvalid")
			@Max(value = 12, message = "error.timeTracking.expiryNoticeInvalid")
			private Integer month;
			@Min(value = 1, message = "error.timeTracking.expiryNoticeInvalid")
			@Max(value = 31, message = "error.timeTracking.expiryNoticeInvalid")
			private Integer day;
			@Min(value = 1, message = "error.timeTracking.expiryNoticeInvalid")
			@Max(value = TimePolicy.EXPIRY_NOTICE_WEEKS_MAX,
					message = "error.timeTracking.expiryNoticeInvalid")
			private Integer weeksBefore;

			/** A day that exists in every year: no 30 February, and no 29 February either. */
			@AssertTrue(message = "error.timeTracking.expiryNoticeInvalid")
			@JsonIgnore
			public boolean isDayValid() {
				if (month == null || day == null) {
					return true;
				}
				return day <= java.time.Month.of(month).minLength();
			}
		}
	}

	/**
	 * The statutory holidays the platform gives its organisation: the region a
	 * holiday calendar is made from and kept filled with, every year, without an
	 * import ({@code availability.HolidayAutoFill}). The organisation may rename
	 * that calendar, edit its days, give it another source or delete it.
	 */
	@Data
	public static class Holidays {

		/** No platform calendar at all. */
		public static final String NONE = "NONE";

		/**
		 * An ISO 3166 code, a country ({@code DE}) or a region of one
		 * ({@code DE-BY}), or {@link #NONE}; null means the country of the
		 * instance's time zone.
		 */
		@Pattern(regexp = "NONE|[A-Za-z]{2}(-[A-Za-z0-9]{1,6}){0,2}", message = "error.availability.rulesUnknown")
		private String region;
	}

	/**
	 * Project templates and relative deadlines (HIN-120). One nullable switch:
	 * null means "no opinion here — use {@code hinata.project-templates.enabled}",
	 * which is what "Use the environment default" writes when an administrator
	 * clears the field.
	 *
	 * <p>The effective value is resolved by
	 * {@code template.ProjectTemplateSettings}, which caches it; nothing reads
	 * this block directly to decide anything.
	 */
	@Data
	public static class ProjectTemplates {

		/** Master switch override; null ⇒ {@code hinata.project-templates.enabled}. */
		private Boolean enabled;

		/**
		 * The organisation's default for how a new relative deadline counts; null ⇒
		 * {@code hinata.project-templates.default-basis}. Owned by the organisation
		 * admins ({@code /api/v1/org/settings}); the admin area's save carries it
		 * forward untouched.
		 */
		private com.ahmadre.hinata.common.RelativeDate.Basis defaultBasis;

		/**
		 * What the switch currently resolves to, for the admin area to show
		 * beside the field it edits. Never stored — filled by the module itself
		 * on the way out, like {@link TimeTracking#getEffective()}.
		 */
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		@JsonInclude(JsonInclude.Include.NON_NULL)
		private ProjectTemplates effective;
	}

	/**
	 * Shift planning (HIN-27). One nullable switch: null means "no opinion here, use
	 * {@code hinata.shifts.enabled}", which is what "Use the environment default"
	 * writes when an administrator clears the field.
	 *
	 * <p>The effective value is resolved by {@code shifts.ShiftSettings}, which
	 * caches it and also refuses it on an instance without Mongo transactions;
	 * nothing reads this block directly to decide anything.
	 */
	@Data
	public static class Shifts {

		/** Master switch override; null ⇒ {@code hinata.shifts.enabled}. */
		private Boolean enabled;

		/**
		 * What the switch currently resolves to, for the admin area to show beside
		 * the field it edits. Never stored; filled by the module on the way out,
		 * like {@link ProjectTemplates#getEffective()}.
		 */
		@Transient
		@JsonProperty(access = JsonProperty.Access.READ_ONLY)
		@JsonInclude(JsonInclude.Include.NON_NULL)
		private Shifts effective;
	}

	/**
	 * Moderation (HIN-26): who runs the instance and where reports and questions about moderation
	 * go, which the app shows to everybody and the stores and the DSA (Art. 11, 12) ask to be
	 * published (read through {@code setup.OperatorContact}); how long decided cases are kept; the
	 * file types switched off; the house rules; the text check. Read through
	 * {@link ServerSettings#moderationOrDefault()}, whose defaults are the ones written here.
	 */
	@Data
	public static class Moderation {

		/** How long a decided case is kept unless an administrator chose otherwise. */
		public static final int DEFAULT_RETENTION_MONTHS = 6;

		/** Who runs the instance, as the imprint names them. */
		@Size(max = 200)
		private String operatorName;

		/** Mailbox for reports and questions about moderation (DSA Art. 11, 12). */
		@Email
		@Size(max = 254)
		private String contactEmail;

		/** The operator's imprint (§ 5 DDG). */
		@HttpsUrl
		@Size(max = 500)
		private String imprintUrl;

		/**
		 * How many months a decided case is kept (HIN-170): six or twelve. Boxed, because the
		 * settings stored before this existed come back without it.
		 */
		@Min(6)
		@Max(12)
		private Integer retentionMonths;

		/** {@link #DEFAULT_RETENTION_MONTHS} unless set. */
		@JsonIgnore
		public int retentionMonthsOrDefault() {
			return retentionMonths == null ? DEFAULT_RETENTION_MONTHS : retentionMonths;
		}

		/**
		 * The file types switched off for uploads (HIN-177). Null in settings stored before it
		 * existed, and from a client that does not send it: a PUT then keeps what is stored.
		 */
		@Valid
		private Uploads uploads;

		/**
		 * The house rules (HIN-175). Null in settings stored before them and from a client that
		 * does not send them: the built-in rules apply, and a PUT keeps what is stored.
		 */
		@Valid
		private Rules rules;

		/**
		 * The text check (HIN-176). Null in settings stored before it and from a client that does
		 * not send it: refusing is on, flagging off, and a PUT keeps what is stored.
		 */
		@Valid
		private Filter filter;

		/** The text check as set, or its defaults: refusing on, flagging off, no own terms. */
		@JsonIgnore
		public Filter filterOrDefault() {
			return filter != null ? filter : new Filter();
		}
	}

	/**
	 * What the text check does on this instance (HIN-176). Own terms only ever refuse, they never
	 * put anything before moderation: otherwise every mention of a works council or of a name could
	 * be sent there, which is keyword surveillance (BetrVG § 87 (1) no. 6).
	 */
	@Data
	public static class Filter {

		public static final int TERMS_MAX = 500;
		public static final int TERM_LENGTH_MAX = 60;

		/** Refuse what the shipped lists name without doubt. Null: on. */
		private Boolean blockEnabled;

		/** Put what the shipped lists find unclear before moderation. Null: off, also after an update. */
		private Boolean flagEnabled;

		/** Own terms that are refused, whatever the switches say. */
		@Size(max = TERMS_MAX)
		private List<@Size(max = TERM_LENGTH_MAX) String> blockTerms;

		/** Own exceptions: words that are never judged on their own. */
		@Size(max = TERMS_MAX)
		private List<@Size(max = TERM_LENGTH_MAX) String> allowTerms;

		@JsonIgnore
		public boolean blocks() {
			return !Boolean.FALSE.equals(blockEnabled);
		}

		@JsonIgnore
		public boolean flags() {
			return Boolean.TRUE.equals(flagEnabled);
		}

		@JsonIgnore
		public List<String> ownBlockTerms() {
			return clean(blockTerms);
		}

		@JsonIgnore
		public List<String> ownAllowTerms() {
			return clean(allowTerms);
		}

		/** Trimmed, without blanks and repeats, in the order given. */
		private static List<String> clean(List<String> terms) {
			if (terms == null) {
				return List.of();
			}
			return terms.stream().filter(java.util.Objects::nonNull).map(String::strip)
					.filter(term -> !term.isEmpty()).distinct().toList();
		}
	}

	/** Where the house rules come from. */
	public enum RulesMode {
		/** The rules that come with Hinata, in nine languages, with the operator and contact filled in. */
		BUILT_IN,
		/** The instance's own text in Markdown. */
		TEXT,
		/** A page of the instance's own, linked from every place the rules are shown. */
		URL
	}

	/**
	 * The house rules of the instance (HIN-175). Every change saved here becomes a version of its
	 * own that is never changed again; the section on how moderation works is always added to it.
	 */
	@Data
	public static class Rules {

		/** Null: the built-in rules. */
		private RulesMode mode;

		/** The rules in Markdown, for {@code TEXT}. */
		@Size(max = 20_000)
		private String text;

		/** Where the rules are published, for {@code URL}. */
		@HttpsUrl
		@Size(max = 500)
		private String url;

		/** Own rules need their text, rules elsewhere their address. */
		@AssertTrue(message = "error.rules.incomplete")
		@JsonIgnore
		public boolean isComplete() {
			return switch (mode == null ? RulesMode.BUILT_IN : mode) {
				case BUILT_IN -> true;
				case TEXT -> text != null && !text.isBlank();
				case URL -> url != null && !url.isBlank();
			};
		}
	}

	/**
	 * Which groups of file types people may not upload on this instance (HIN-177): attachments,
	 * embedded images and voice messages. Switching a group off only ever narrows the safe list;
	 * nothing here can widen it.
	 */
	@Data
	public static class Uploads {

		/** Null or empty: every group of the safe list is open. */
		private Set<UploadGroup> disabledGroups;
	}

	/**
	 * Security audit logging. {@code enabled} is the master switch — when off,
	 * nothing is recorded regardless of {@code events}. {@code events} maps an
	 * {@code AuditAction} name to whether that specific event is captured; a
	 * missing key falls back to the action's built-in default, so newly added
	 * event types are on by default until an admin opts out.
	 */
	@Data
	public static class Audit {
		/** Master on/off switch for all audit logging. */
		private boolean enabled = true;
		/** Per-event-type capture flags, keyed by {@code AuditAction} name. */
		private Map<String, Boolean> events = new LinkedHashMap<>();
		/** Days to keep audit records before the nightly retention sweep drops them. */
		private int retentionDays = 365;
	}
}
