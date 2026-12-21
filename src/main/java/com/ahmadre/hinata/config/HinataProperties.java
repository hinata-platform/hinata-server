package com.ahmadre.hinata.config;

import com.ahmadre.hinata.common.ApprovalPeriodConsistent;
import com.ahmadre.hinata.common.TimePolicy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Central, environment-driven configuration. Every value can be supplied via
 * HINATA_* environment variables (relaxed binding), see .env.example.
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "hinata")
public class HinataProperties {

	/** Public base URL of this server, e.g. https://hinata.example.org */
	@NotBlank
	private String baseUrl = "http://localhost:8080";

	/**
	 * Public base URL of the Flutter frontend (web app), e.g.
	 * {@code http://localhost:3000}. Email deep links point here so the user lands
	 * on a real in-app page rather than a backend-rendered form. Blank ⇒ falls
	 * back to {@link #baseUrl}.
	 */
	private String webBaseUrl = "";

	/** Optional defaults used to pre-fill or skip the first-run setup wizard. */
	private Setup setup = new Setup();

	/**
	 * Key for secrets stored in the database ({@code HINATA_DATA_SECRET}): two-factor
	 * secrets, the mail, sign-in and Git provider passwords in the settings, mailbox
	 * passwords and the push gateway secret. Base64 of at least 32 bytes. Without it
	 * they are stored as before; with it they are written encrypted, and values stored
	 * before are carried over once after startup.
	 */
	private String dataSecret = "";

	/** Frontend base URL for deep links ({@link #webBaseUrl} or {@link #baseUrl}). */
	public String webBase() {
		String url = (webBaseUrl != null && !webBaseUrl.isBlank()) ? webBaseUrl : baseUrl;
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}

	/** Email deep link to the in-app invitation-acceptance page. */
	public String inviteLink(String token) {
		return webBase() + "/invite?token=" + enc(token) + "&server=" + enc(baseUrl);
	}

	/** Email deep link to the in-app password-reset page. */
	public String resetLink(String token) {
		return webBase() + "/reset-password?token=" + enc(token) + "&server=" + enc(baseUrl);
	}

	private static String enc(String value) {
		return java.net.URLEncoder.encode(value == null ? "" : value,
				java.nio.charset.StandardCharsets.UTF_8);
	}

	private Jwt jwt = new Jwt();
	private RateLimit rateLimit = new RateLimit();
	private Cors cors = new Cors();
	private App app = new App();
	private Storage storage = new Storage();
	private Security security = new Security();
	private Mongodb mongodb = new Mongodb();
	private Demo demo = new Demo();
	private Gateway gateway = new Gateway();
	private GitIntegration gitIntegration = new GitIntegration();
	private Mcp mcp = new Mcp();
	@Valid
	private TimeTracking timeTracking = new TimeTracking();
	private Notification notification = new Notification();
	private Ics ics = new Ics();
	@Valid
	private Availability availability = new Availability();
	private ProjectTemplates projectTemplates = new ProjectTemplates();
	private Shifts shifts = new Shifts();
	private Moderation moderation = new Moderation();

	/**
	 * Moderation defaults (HIN-26). The contact an administrator stores in the admin area wins;
	 * this one stands in until they do, so a deployment can publish one from the start.
	 */
	@Getter
	@Setter
	public static class Moderation {

		/** Mailbox for reports and questions about moderation, as {@code HINATA_MODERATION_CONTACT_EMAIL}. */
		private String contactEmail;
	}

	/** Tuning for the notification fan-out that is not a per-user preference. */
	@Getter
	@Setter
	public static class Notification {
		private Watch watch = new Watch();
	}

	/**
	 * How long the e-mail for a watched issue waits before it is sent. Only the
	 * watcher stream is bundled — every other notification mail stays immediate.
	 *
	 * <p>Both windows are properties rather than constants because the right
	 * values depend on how an instance is used: a team that edits in long focused
	 * sessions wants a longer quiet window than one that touches issues in
	 * passing, and neither should need a deployment to find that out.
	 */
	@Getter
	@Setter
	public static class Watch {
		/**
		 * Nothing more happened to the issue for this long ⇒ the editing has
		 * settled, send what accumulated.
		 */
		private java.time.Duration quietWindow = java.time.Duration.ofMinutes(5);
		/**
		 * Ceiling measured from the first unsent change, so continuous editing
		 * cannot starve the debounce and hold a mail back indefinitely.
		 */
		private java.time.Duration maxDelay = java.time.Duration.ofMinutes(30);
	}

	/**
	 * Hinata Connect — the single central service every Hinata server uses for the
	 * published client app: push fan-out (it owns the published app's FCM credentials)
	 * and the verified universal-link relay (invite/reset deep links). The URL is a
	 * constant shared by all self-hosted servers; only override for testing. Push
	 * is no longer configured per-server (no Firebase needed on a self-hoster).
	 */
	@Getter
	@Setter
	public static class Gateway {
		private boolean enabled = true;
		/** Base URL of the central gateway, e.g. https://connect.hinata.ahmadre.com */
		private String baseUrl = "https://connect.hinata.ahmadre.com";
	}

	/**
	 * Git integration — per-project repository connections + development
	 * automation. OAuth is brokered <em>server-side</em>; the client never
	 * receives a provider token. Provider client id/secret pairs enable the real
	 * OAuth app flow; where they are blank the connect wizard's owner/repo picking
	 * is served from an emulated account graph, so the whole flow is still
	 * exercisable end-to-end and the app carries no fixture data.
	 */
	@Getter
	@Setter
	public static class GitIntegration {
		private String githubClientId = "";
		private String githubClientSecret = "";
		private String gitlabClientId = "";
		private String gitlabClientSecret = "";
		private String bitbucketClientId = "";
		private String bitbucketClientSecret = "";
		/** Public base URL provider webhooks POST to, e.g. {@code https://…/api/v1/webhooks/git}. */
		private String webhookBaseUrl = "";
		/**
		 * Self-hosted Git servers people may connect with an access token
		 * ({@code HINATA_GIT_SELF_HOSTED_HOSTS}), each as {@code provider=host[:port]}
		 * with provider {@code gitlab} or {@code github}, or {@code provider=*.domain}
		 * for the subdomains of one domain. Empty allows none; see
		 * {@code git.SelfHostedGitHosts}.
		 */
		private List<String> selfHostedHosts = List.of();
	}

	/**
	 * External calendars read over ICS: holiday calendars an administrator imports
	 * and calendar subscriptions a person adds. Both make this server connect to a
	 * host somebody else named, so how that happens is fixed in
	 * {@code ics.IcsFetcher} and not configurable. What an operator sets here is
	 * the key stored addresses are encrypted with, and which hosts to allow or
	 * refuse.
	 */
	@Getter
	@Setter
	public static class Ics {
		/**
		 * Base64 key of at least 32 bytes that subscription URLs are encrypted with
		 * ({@code HINATA_ICS_SECRET}). There is deliberately no default: without a
		 * key the server refuses to store a subscription rather than encrypting it
		 * under a secret anyone who reads this file knows.
		 */
		private String secret = "";
		/**
		 * Hosts calendars may be fetched from; empty means any public host. An entry
		 * is a host name ({@code calendar.google.com}) or a wildcard for the
		 * subdomains of one ({@code *.example.org}). It never opens a private or
		 * loopback address: that refusal does not consult this list.
		 */
		private List<String> allowedHosts = List.of();
		/** Hosts calendars are never fetched from, in the same notation; checked before the allow list. */
		private List<String> deniedHosts = List.of();
	}

	/** Defaults for capacity planning: working-time patterns, absences and holidays (HIN-91). */
	@Getter
	@Setter
	public static class Availability {
		/**
		 * The planned minutes per weekday, Monday first, for everybody without a pattern of their
		 * own ({@code HINATA_AVAILABILITY_DEFAULT_WEEKDAY_MINUTES=480,480,480,480,480,0,0}).
		 */
		@Size(min = 7, max = 7)
		private List<@Min(0) @Max(1440) Integer> defaultWeekdayMinutes = List.of(480, 480, 480, 480, 480, 0, 0);
	}

	/**
	 * Project templates and deadlines kept relative to a project's event date
	 * (HIN-120).
	 *
	 * <p>Off by default, like every module that brings routes and screens of its
	 * own: an instance that upgrades keeps exactly the projects it had until
	 * somebody chooses otherwise. Also published as the {@code project_templates}
	 * client flag, and an administrator's stored value in
	 * {@code ServerSettings.ProjectTemplates} wins over what is set here.
	 */
	@Getter
	@Setter
	public static class ProjectTemplates {

		/**
		 * Master switch for copying projects, marking one as a template and
		 * keeping a deadline as an offset from the project's event date.
		 */
		private boolean enabled = false;

		/**
		 * How many projects one person may copy per hour. Zero or less switches the budget off.
		 *
		 * <p>A budget rather than a rule about who may copy: one copy is already bounded at 500
		 * issues and 100 MB of files, and what nothing bounded was the number of copies. Set
		 * generously — somebody planning a term's events makes a handful in a sitting.
		 */
		private int copiesPerHour = 20;

		/**
		 * How a new relative deadline counts when neither its project nor the
		 * organisation says otherwise. Calendar days: "28 days before" needs no
		 * holiday calendar to mean what it says.
		 */
		private com.ahmadre.hinata.common.RelativeDate.Basis defaultBasis =
				com.ahmadre.hinata.common.RelativeDate.Basis.CALENDAR;
	}

	/**
	 * Shift planning (HIN-27): events, shifts and who covers them.
	 *
	 * <p>Off by default, like every module that brings routes and screens of its own. Also
	 * published as the {@code shift_planning} client flag, and an administrator's stored value in
	 * {@code ServerSettings.Shifts} wins over what is set here. Neither switch takes effect without
	 * {@link Mongodb#isTransactionsEnabled()}: assigning a shift runs in a transaction, and a
	 * module that silently dropped its atomicity would double-book the last place.
	 */
	@Getter
	@Setter
	public static class Shifts {

		/** Master switch for shift planning. */
		private boolean enabled = false;

		/**
		 * How long an assignment is kept after its shift ended, in months (HIN-43). Assignments are
		 * a record of who worked when; the nightly retention run deletes them after this.
		 */
		private int retentionMonths = 12;

		/**
		 * HIN-162: how close to its start a shift still takes people from its waiting list, in
		 * minutes. Closer than this a freed place stays open for the planners, so a place freed
		 * shortly before the start does not set off a chain of notices.
		 */
		private int waitlistCutoffMinutes = 120;
	}

	/**
	 * Demo / test data seeding. Runs for local dev and integration tests that need a populated,
	 * deterministic workspace, and on a review instance: the {@code prod} profile together with
	 * the {@code demo} profile (see {@code DemoSeeder}). {@code prod} alone never seeds.
	 */
	@Getter
	@Setter
	public static class Demo {
		/** Seed the demo workspace on boot. Idempotent: skipped once any project exists. */
		private boolean seed = false;
		/**
		 * Wipe the existing workspace (users, projects, boards, sprints, issues,
		 * teams, tracked work) and re-seed on every boot, so tests get the same
		 * deterministic dataset. Requires {@link #seed} = true. Ignored in prod.
		 */
		private boolean reset = false;

		/**
		 * Password of the seeded {@code admin}. Required under {@code prod}; without it the local
		 * demo password is used.
		 */
		private String adminPassword;
		/** Password of the {@code reviewer} account (profile {@code demo}); required under {@code prod}. */
		private String reviewerPassword;
		/** Password of the {@code moderator} account (profile {@code demo}); required under {@code prod}. */
		private String moderatorPassword;

		/** Domain of the seeded accounts' addresses; a review instance uses one that takes no mail. */
		private String emailDomain = "hinata.dev";

		/** Keys of the projects every account that joins becomes a member of (profile {@code demo}). */
		private List<String> joinProjects = new ArrayList<>();

		/**
		 * When the workspace is wiped and seeded again (profile {@code demo}), as a Spring cron
		 * expression; blank or {@code -} never.
		 */
		private String resetCron = "";
		/** The zone {@link #resetCron} is read in. */
		private String resetZone = "Europe/Berlin";

		/** Moderation mailbox shown with the house rules (profile {@code demo}); blank keeps what is set. */
		private String moderationContact;
		/** Operator named in the imprint (profile {@code demo}); blank keeps what is set. */
		private String operatorName;
		/** The operator's imprint (profile {@code demo}); blank keeps what is set. */
		private String imprintUrl;
	}

	@Getter
	@Setter
	public static class Security {
		/**
		 * CIDR ranges of reverse proxies that are allowed to set
		 * {@code X-Forwarded-For}. When empty (the secure default) the header is
		 * ignored entirely and the direct socket address is used, so a client
		 * cannot spoof its IP to bypass rate limiting or the login lockout
		 * (OWASP A07). Behind a proxy/tunnel, set this to the proxy's address,
		 * e.g. {@code 127.0.0.1/32} for a local ngrok agent.
		 */
		private List<String> trustedProxies = List.of();
		/**
		 * Default minimum length for user passwords. This is only the fallback:
		 * an admin can raise it at runtime via the Security settings panel, and
		 * {@link com.ahmadre.hinata.auth.SecurityPolicy} resolves the effective
		 * value (DB override wins over this env default).
		 */
		@Min(8)
		private int passwordMinLength = 10;
	}

	@Getter
	@Setter
	public static class Mongodb {
		private Tls tls = new Tls();

		/**
		 * Enables real multi-document transactions by registering a
		 * {@code MongoTransactionManager} (see {@code MongoTxConfig}). Requires the
		 * database to be a replica set / mongos — prod is a replica set, so it is on
		 * there; local/standalone dev leaves it {@code false} (a standalone mongod
		 * rejects transactions).
		 */
		private boolean transactionsEnabled = false;

		/**
		 * Mutual-TLS / X.509 settings for the MongoDB connection. When enabled,
		 * the driver presents the configured client certificate (keystore) and
		 * verifies the server against the CA (truststore); combine with
		 * {@code authMechanism=MONGODB-X509&authSource=$external} in the URI.
		 */
		@Getter
		@Setter
		public static class Tls {
			private boolean enabled = false;
			/** PKCS#12 keystore holding the client certificate + private key. */
			private String keyStore = "";
			private String keyStorePassword = "";
			/** PKCS#12/JKS truststore holding the CA that signed the server cert. */
			private String trustStore = "";
			private String trustStorePassword = "";
		}
	}

	@Getter
	@Setter
	public static class Setup {
		/** Organization shown in the app, e.g. "Example Organization". */
		private String organizationName;
		private String adminEmail;
		private String adminUsername;
		private String adminPassword;
		private String adminDisplayName;
		/** If true and all admin values are present, setup completes automatically on boot. */
		private boolean autoComplete = false;
	}

	@Getter
	@Setter
	public static class Jwt {
		/** HS512 secret of at least 64 bytes, from HINATA_JWT_SECRET; checked by JwtSecretCheck. */
		private String secret;
		@Min(60)
		private long accessTokenSeconds = 900;
		@Min(300)
		private long refreshTokenSeconds = 1209600; // 14 days
	}

	@Getter
	@Setter
	public static class RateLimit {
		private boolean enabled = true;
		/** Requests per minute per client IP for the general API. */
		@Min(10)
		private int apiPerMinute = 300;
		/** Requests per minute per client IP for authentication endpoints. */
		@Min(3)
		private int authPerMinute = 10;
		/**
		 * Token refreshes a minute, per client IP. Its own budget, because a refresh presents a
		 * token this server signed rather than a guess at a password — see
		 * {@code RateLimitFilter.REFRESH_PATH}.
		 */
		@Min(10)
		private int refreshPerMinute = 60;
		/**
		 * Requests per minute per client IP for the browser redirects of a single sign-on: the one
		 * that starts the handshake and the one the identity provider comes back to. Its own budget
		 * because a whole office behind one address signs in through it — the password endpoints'
		 * ten a minute would turn a Monday morning into a queue — while the general three hundred
		 * is more than a door needs.
		 */
		@Min(6)
		private int ssoPerMinute = 60;
		/**
		 * Requests per minute per client IP for the MCP endpoint. Kept on its own
		 * budget so AI-client traffic can neither exhaust nor be exhausted by the
		 * general API bucket.
		 */
		@Min(10)
		private int mcpPerMinute = 120;
		/**
		 * Single-issue exports per minute, per caller. Laying out a PDF or building
		 * an OPC package costs real CPU on a request thread, so this sits far below
		 * the general budget and is keyed by the user rather than by the address —
		 * an office behind one NAT is not one budget.
		 */
		@Min(1)
		private int exportsPerMinute = 12;
		/**
		 * Absence requests and sick reports per person per day.
		 *
		 * <p>A day rather than a minute: filing leave is a deliberate act somebody does a handful
		 * of times a year, and a per-minute budget would still let a loop write a thousand
		 * requests into everybody's inbox before lunch. Generous enough that nobody correcting
		 * their plans ever meets it (HIN-117).
		 */
		@Min(1)
		private int timeOffRequestsPerDay = 50;
		/**
		 * Live Activity tokens one person may register per hour. Every token is a
		 * target the server pushes to through the gateway, whose budget all
		 * instances share; an iPhone registers one per timer it shows and again when
		 * APNs rotates it, which stays far below this.
		 */
		@Min(1)
		private int liveActivityRegistrationsPerHour = 20;
		/** Failed logins per account before a temporary database-backed block. */
		@Min(3)
		private int maxLoginFailures = 5;
		/** Minutes an account/IP pair stays blocked after too many failures. */
		@Min(1)
		private int loginBlockMinutes = 15;
	}

	@Getter
	@Setter
	public static class Cors {
		private List<String> allowedOrigins = List.of();
	}

	/** Values served to the Flutter app via /api/v1/meta. */
	@Getter
	@Setter
	public static class App {
		/** Minimum app version; older clients are forced to update. */
		private String minVersion = "1.0.0";
		private String privacyPolicyUrl = "";
		/** App Store listing the iOS app links to when an update is required. */
		private String iosStoreUrl = "";
		/** Play Store listing the Android app links to when an update is required. */
		private String androidStoreUrl = "";
		/** Mac App Store listing the macOS app links to when an update is required. */
		private String macosStoreUrl = "";
		/** Microsoft Store listing the Windows app links to when an update is required. */
		private String windowsStoreUrl = "";
		/**
		 * Where the Linux app sends a user who has to update. There is no single Linux
		 * store, so this is whatever fits the way you ship: a Flathub page, your own
		 * download page, a distribution's package listing.
		 */
		private String linuxStoreUrl = "";
		/** Deep link scheme the app registers for SSO callbacks. */
		private String callbackScheme = "hinata";
		private Map<String, Boolean> featureFlags = Map.of();

		/**
		 * Master switch for local (email/password) authentication. When false, local
		 * sign-in, self-registration and forgot-password are all disabled and users
		 * must authenticate via SSO. Overridable at runtime in the admin settings.
		 */
		private boolean localAuthEnabled = true;

		/** Whether the public self-registration (sign-up) flow is open. */
		private boolean registrationEnabled = true;

		/**
		 * When true, a self-registered user who has verified their email, and anyone
		 * signing in through SSO for the first time (HP-23), still needs an admin to
		 * approve them before they can sign in. Default off.
		 */
		private boolean requireAdminApproval = false;
	}

	/**
	 * MCP (Model Context Protocol) server. Exposes a curated set of read/write
	 * tools to AI clients (Claude, Cursor, …), authenticated with scoped Personal
	 * Access Tokens on the dedicated {@code /mcp} endpoint. These are the ENV
	 * defaults; an admin can override {@code enabled}/{@code maxPatsPerUser} at
	 * runtime via {@code ServerSettings} (DB-overrides-ENV, see {@code McpSettings}).
	 */
	@Getter
	@Setter
	public static class Mcp {
		/** Feature master switch. Gates the /mcp transport, PAT UI and tools. */
		private boolean enabled = true;
		/** Advertised MCP server name (also {@code spring.ai.mcp.server.name}). */
		private String serverName = "hinata";
		/** Max active Personal Access Tokens a single user may hold. */
		@Min(1)
		private int maxPatsPerUser = 20;
		/** Default PAT lifetime in days when none is given. {@code 0} ⇒ never expires. */
		@Min(0)
		private long defaultTokenTtlDays = 90;

		/**
		 * Phase-2 OAuth 2.1 authorization server for the MCP resource. When enabled,
		 * this server advertises RFC 9728 / RFC 8414 metadata and runs the
		 * authorization-code (PKCE) + refresh flows so AI clients can connect with a
		 * one-click "Connect" button (no PAT paste). PATs keep working regardless.
		 */
		private boolean oauthEnabled = true;
		/** Allow anonymous RFC 7591 Dynamic Client Registration (Claude needs it). */
		private boolean dynamicClientRegistration = true;
		/** MCP OAuth access-token lifetime (seconds). */
		@Min(60)
		private long accessTokenTtlSeconds = 3600;
		/** Authorization-code lifetime (seconds) — single-use, kept short. */
		@Min(30)
		private long authCodeTtlSeconds = 120;
		/** Refresh-token lifetime (days). */
		@Min(1)
		private long refreshTokenTtlDays = 30;

		/**
		 * Largest attachment, in megabytes, the {@code get_attachment} tool will
		 * read at all. An MCP response lands in a model's context window, and
		 * base64 inflates a file by a third — so this is deliberately far below
		 * the upload limit. Anything larger answers with metadata and a pointer to
		 * the app, never with truncated bytes.
		 */
		@Min(1)
		private int attachmentMaxMb = 5;

		/**
		 * Default width, in pixels, images are downscaled to before being
		 * returned. 1600 keeps the text in a screenshot readable at a fraction of
		 * the original's bytes. A caller may ask for less, and for more up to the
		 * server's own ceiling.
		 */
		@Min(320)
		private int attachmentImageWidth = 1600;

		/** Longest text or PDF extract returned, in characters, before truncation. */
		@Min(1000)
		private int attachmentTextChars = 20000;

		/**
		 * {@code get_attachment} calls per minute, per caller. Downscaling and PDF
		 * text extraction are CPU-bound, so this bucket sits well below the /mcp
		 * per-IP budget and is keyed by the user, not the address.
		 */
		@Min(1)
		private int attachmentReadsPerMinute = 20;
	}

	/**
	 * Time tracking: the environment defaults for the module switch and for every
	 * policy behind it. An administrator overrides any of them at runtime through
	 * {@code ServerSettings.TimeTracking}; the effective value is resolved by
	 * {@code timetracking.TimeTrackingSettings} (DB override per field, else the
	 * default here).
	 *
	 * <p>Every policy that could be used to watch a person rather than to record
	 * work defaults to <em>off</em>. That is not caution for its own sake: under
	 * § 87 Abs. 1 Nr. 6 BetrVG a technical facility suited to monitoring conduct
	 * or performance needs the works council's agreement before it runs, so an
	 * instance that has not had that conversation must come up with those
	 * features silent. An operator turns them on deliberately, one at a time.
	 *
	 * <p>Nothing here is a hardcoded rhythm either. How often timesheets are
	 * submitted is {@link ApprovalPeriod}, an operator's choice down to "a span
	 * they pick themselves" — there is deliberately no constant anywhere in the
	 * code that says a week or a month.
	 */
	@Getter
	@Setter
	public static class TimeTracking {

		/**
		 * Master switch for the extended module (timers, calendar, approvals,
		 * availability, billing). Off by default: an instance that upgrades keeps
		 * exactly the 1.x time tracking it had until someone chooses otherwise.
		 */
		private boolean advancedEnabled = false;

		/**
		 * Absence management 2.0: types with their own rules, yearly
		 * entitlements, balances and requests. Off by default, and off it
		 * stays until an administrator switches it on in the admin area —
		 * holiday principles and the holiday plan are subject to co-determination
		 * under § 87 Abs. 1 Nr. 5 BetrVG, so a deployment must not arrive with
		 * them running.
		 *
		 * <p>Only has an effect while {@link #advancedEnabled} is on: the module
		 * counts days from working patterns, holiday calendars and capacity,
		 * which are the extended module's. A switch that read "on" while its
		 * foundation was off would be a screen telling an untruth.
		 */
		private boolean absenceManagementEnabled = false;

		/**
		 * User ids that keep absence types, entitlements and balances for
		 * everybody. Empty (the default) means administrators only, which is the
		 * narrower circle and therefore the right default for a list whose
		 * members see sick days as sick days (Art. 9 DSGVO).
		 */
		private List<String> absenceManagers = new ArrayList<>();

		/**
		 * How much of other people's absences the team calendar shows. Off by
		 * default: a calendar of who is away when is a holiday plan, which is
		 * co-determined (§ 87 Abs. 1 Nr. 5 BetrVG) before anybody sees it.
		 */
		private TimePolicy.AbsenceCalendar absenceCalendarVisibility = TimePolicy.AbsenceCalendar.OFF;

		/** Which fields an entry must carry to be accepted. */
		private RequiredFields requiredFields = new RequiredFields();

		/**
		 * Entries <em>before</em> this day can no longer be written — the day
		 * itself stays open. Null (the default) means no lock; set it from
		 * {@code HINATA_TIME_TRACKING_LOCK_BEFORE} as an ISO date.
		 *
		 * <p>A date in the future is refused when an administrator saves one
		 * ({@code error.time.lockDateInFuture}) and clamped to today when it
		 * arrives from here, because a deployment variable has nobody to tell:
		 * a freeze that reaches into tomorrow would stop the recording of
		 * working time that is being performed right now, which is the one thing
		 * § 16 Abs. 2 ArbZG requires the system to be able to do.
		 */
		private LocalDate lockBefore;

		/** How reported durations are folded onto an increment. */
		@Valid
		private Rounding rounding = new Rounding();

		/** Only tags an administrator has defined may be used. */
		private boolean limitTagAccess = false;

		/** What {@code billable} is set to when an entry does not say. */
		private boolean defaultBillable = false;

		/** Rates, costs and invoices. Monitoring-capable via cost per person ⇒ off. */
		private boolean billingEnabled = false;

		/** ISO-4217 code the billing figures are expressed in. */
		@Pattern(regexp = "^[A-Z]{3}$")
		private String currency = "EUR";

		/**
		 * What every invoice number starts with, before the year and the running number
		 * ({@code INV-2026-00001}). One sequence per prefix and year, so changing it starts a
		 * new one rather than continuing the old.
		 */
		@Pattern(regexp = "^[A-Z0-9]{1,10}$")
		private String invoicePrefix = "INV";

		/**
		 * Whether a project lead sees the entries of the project's members with
		 * the person attached. Off ⇒ leads see the project's totals, not who
		 * booked them (R2).
		 */
		private boolean leadsSeeMemberEntries = false;

		/** Timesheet submission and approval. Off by default (R2). */
		private boolean approvalsEnabled = false;

		/** How often a timesheet is submitted. Absent ⇒ monthly. */
		@Valid
		private ApprovalPeriod approvalPeriod = new ApprovalPeriod();

		/**
		 * How many days back a day may be recorded. A typo guard, not a deadline:
		 * a day beyond it is opened by an administrator's lock exception, never
		 * refused for good — a late record is better than none (§ 16 Abs. 2 ArbZG).
		 */
		@Min(1)
		@Max(TimePolicy.MAX_DAYS_BACK_CEILING)
		private int maxDaysBack = TimePolicy.MAX_DAYS_BACK_DEFAULT;

		/**
		 * After how many days a person is told, on their own entry, that it was
		 * recorded late. Null (the default) ⇒ no hint. Never seven by default:
		 * the seven-day rule of § 17 Abs. 1 MiLoG applies to some sectors and to
		 * marginal employment only, and the hint never blocks anything.
		 */
		@Min(1)
		@Max(TimePolicy.LATE_ENTRY_HINT_MAX_DAYS)
		private Integer lateEntryHintDays;

		/** Workload reports (booked against capacity). Monitoring-capable ⇒ off. */
		private boolean workloadReportsEnabled = false;

		/** The report "absences and balances" (HIN-119). Off by default. */
		private boolean absenceReportsEnabled = false;

		/** The absence rate per person in that report, keepers only. Conduct and health data ⇒ off. */
		private boolean absenceRateEnabled = false;

		/** How long sick details, closed requests and the leave journal are kept. */
		@Valid
		private TimeOffRetention timeOffRetention = new TimeOffRetention();

		/** When people are told that leave is about to lapse. */
		@Valid
		private ExpiryNotice expiryNotice = new ExpiryNotice();

		/** Budget and estimate alerts to leads. Off by default. */
		private boolean alertsEnabled = false;

		/** Personal target reminders — only ever to the person themselves. Off by default. */
		private boolean targetRemindersEnabled = false;

		/** A daily target people are offered to take over, in minutes; null ⇒ no suggestion. */
		@Min(0)
		@Max(TimePolicy.MAX_DAILY_TARGET_MINUTES)
		private Integer suggestedDailyTargetMinutes;

		/** A weekly target people are offered to take over, in minutes; null ⇒ no suggestion. */
		@Min(0)
		@Max(TimePolicy.MAX_WEEKLY_TARGET_MINUTES)
		private Integer suggestedWeeklyTargetMinutes;

		/** German working-hours-act self-hints (own day over 10 h, short rest). Off by default. */
		private boolean arbzgHintsEnabled = false;

		/** How long entries and their free text are kept. */
		@Valid
		private Retention retention = new Retention();

		/** The privacy notice shown before the module is first used. Blank ⇒ the built-in template. */
		@Size(max = 20000)
		private String privacyNotice = "";

		/** Subscribing to external calendars (ICS). Off by default. */
		private boolean icsImportEnabled = false;

		/** Which fields an entry must carry. All optional by default, as in 1.x. */
		@Getter
		@Setter
		public static class RequiredFields {
			private boolean project = false;
			private boolean issue = false;
			private boolean description = false;
			private boolean tag = false;
		}

		/** Rounding of reported durations — a reporting parameter, never a rewrite of the entry. */
		@Getter
		@Setter
		public static class Rounding {
			private TimePolicy.Rounding mode = TimePolicy.Rounding.NONE;
			/** Increment in minutes the mode folds onto (5, 10, 15, 30, 60). */
			@Min(1)
			@Max(60)
			private int increment = 15;
		}

		/**
		 * The submission rhythm. {@code weekStartsOn} belongs to WEEKLY,
		 * {@code anchorDate} to BIWEEKLY/CUSTOM_DAYS, {@code days} to CUSTOM_DAYS —
		 * {@code ApprovalPeriodConsistent} states which combination is coherent, in
		 * one place, for both the defaults here and the stored override.
		 *
		 * <p>A counted rhythm begins exactly on its {@code anchorDate} and is not
		 * snapped to {@code weekStartsOn}: picking the day a biweekly run starts is
		 * the more specific of the two statements, and moving it to the nearest
		 * Monday behind the operator's back would shift every period they preview.
		 * {@code ApprovalPeriods} is where that is computed and said.
		 */
		@Getter
		@Setter
		@ApprovalPeriodConsistent
		public static class ApprovalPeriod implements ApprovalPeriodConsistent.Period {
			private TimePolicy.ApprovalPeriod type = TimePolicy.ApprovalPeriod.MONTHLY;
			private DayOfWeek weekStartsOn = DayOfWeek.MONDAY;
			private LocalDate anchorDate;
			@Min(1)
			@Max(TimePolicy.PERIOD_MAX_DAYS)
			private Integer days;
		}

		/**
		 * Retention in months, counted from the entry's day. {@code 0} — the
		 * default for both — keeps data indefinitely, which is what an instance
		 * without a deletion concept should do rather than quietly destroying
		 * records.
		 *
		 * <p>The two are not the same rule, and the difference is the whole
		 * point:
		 *
		 * <ul>
		 * <li>{@code descriptionPurgeMonths} empties the free text on the entries
		 * of <em>people whose account has been deleted</em>, and only those. The
		 * hours stay, because they are the project's record of what the work
		 * cost; the sentence somebody typed about their afternoon is the part
		 * that still describes a person after they have gone (Art. 5 Abs. 1
		 * lit. e DSGVO). Applying it to everyone would destroy the notes of
		 * people who are still here and still relying on them.</li>
		 * <li>{@code entryPurgeMonths} removes the entry itself, for everyone. An
		 * operator keeping to § 16 Abs. 2 ArbZG / § 17 MiLoG sets 24 here.</li>
		 * </ul>
		 *
		 * <p>Enforcement is stage 8's {@code TimeRetentionJob}; this stage stores
		 * the operator's answer. Whoever writes that job: the admin area states
		 * these two rules in nine languages, and they are the specification.
		 */
		@Getter
		@Setter
		public static class Retention {
			@Min(0)
			@Max(TimePolicy.RETENTION_MAX_MONTHS)
			private int descriptionPurgeMonths = 0;
			@Min(0)
			@Max(TimePolicy.RETENTION_MAX_MONTHS)
			private int entryPurgeMonths = 0;
		}

		/**
		 * Retention of absence records (HIN-119). Sick details are coarsened after twelve months
		 * and closed requests removed after thirty-six; the journal is kept ({@code 0}) unless an
		 * operator sets a number of years, never fewer than three.
		 */
		@Getter
		@Setter
		public static class TimeOffRetention {
			@Min(0)
			@Max(TimePolicy.RETENTION_MAX_MONTHS)
			private int sickDetailPurgeMonths = TimePolicy.SICK_DETAIL_PURGE_DEFAULT_MONTHS;
			@Min(0)
			@Max(TimePolicy.RETENTION_MAX_MONTHS)
			private int requestPurgeMonths = TimePolicy.REQUEST_PURGE_DEFAULT_MONTHS;
			@Min(0)
			@Max(TimePolicy.LEDGER_RETENTION_MAX_YEARS)
			private int ledgerPurgeYears = 0;
		}

		/**
		 * When people are told that leave is about to lapse: on 1 October, and six weeks before
		 * the day it lapses. Without such a notice no leave lapses at all (BAG 19.02.2019 –
		 * 9 AZR 541/15).
		 */
		@Getter
		@Setter
		public static class ExpiryNotice {
			@Min(1)
			@Max(12)
			private int month = 10;
			@Min(1)
			@Max(31)
			private int day = 1;
			@Min(1)
			@Max(TimePolicy.EXPIRY_NOTICE_WEEKS_MAX)
			private int weeksBefore = 6;
		}
	}

	@Getter
	@Setter
	public static class Storage {
		/**
		 * Object-storage backend: {@code s3} (SeaweedFS, MinIO, AWS S3, Google Cloud Storage
		 * via its S3-interoperable XML API, Cloudflare R2, DigitalOcean Spaces, …)
		 * or {@code azure} (Azure Blob Storage via its native API).
		 */
		private String provider = "s3";
		private String endpoint = "http://localhost:9000";
		private String accessKey = "";
		private String secretKey = "";
		private String bucket = "hinata";
		private String region = "us-east-1";
		/**
		 * S3 URL addressing: {@code auto} (virtual-host style for AWS endpoints,
		 * path style otherwise — right for almost everyone), {@code virtual-host},
		 * or {@code path}.
		 */
		private String addressingStyle = "auto";
		/**
		 * Server-side encryption asked of the S3 store for every object written or copied:
		 * empty for none (the store's own default applies), or {@code AES256} for SSE-S3, under
		 * keys the store manages. For a store whose default does not encrypt everything; the
		 * bundled SeaweedFS sets a bucket default as well, so neither has to be relied on alone.
		 */
		private String sse = "";
		/**
		 * Azure Blob Storage connection string (from the storage account's
		 * "Access keys" blade). Only read when {@code provider=azure}; the
		 * {@code bucket} property doubles as the blob container name.
		 */
		private String azureConnectionString = "";
		/** Max size of a single uploaded file in megabytes. */
		@Min(1)
		private int maxUploadMb = 25;
		/** Max number of files accepted in one upload batch / request. */
		@Min(1)
		private int maxFilesPerRequest = 10;
		/** Max aggregate size of one upload batch / request in megabytes. */
		@Min(1)
		private int maxRequestMb = 100;
		/**
		 * Grace period, in hours, before an unreferenced inline-Markdown image
		 * (under the {@code media/} prefix) is swept from the bucket. The grace
		 * window protects images that were just uploaded but whose content has not
		 * been saved yet. {@code 0} disables the orphan sweep entirely.
		 */
		@Min(0)
		private int mediaOrphanGraceHours = 24;
		private List<String> allowedContentTypes = List.of(
				// image/svg+xml intentionally excluded: SVG can carry inline
				// JavaScript (stored-XSS risk if ever rendered inline).
				"image/png", "image/jpeg", "image/gif", "image/webp",
				"application/pdf", "text/plain", "text/csv", "application/zip",
				"application/json", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
				"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
	}
}
