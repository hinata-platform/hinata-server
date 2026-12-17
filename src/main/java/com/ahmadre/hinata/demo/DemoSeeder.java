package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.article.Article;
import com.ahmadre.hinata.article.ArticleRepository;
import com.ahmadre.hinata.richtext.RichText;
import com.ahmadre.hinata.richtext.RichTextService;
import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditLog;
import com.ahmadre.hinata.board.AgileBoard;
import com.ahmadre.hinata.board.AgileBoardRepository;
import com.ahmadre.hinata.board.Sprint;
import com.ahmadre.hinata.board.SprintRepository;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.git.GitDevInfo;
import com.ahmadre.hinata.git.GitDevInfoRepository;
import com.ahmadre.hinata.git.GitService;
import com.ahmadre.hinata.ics.IcsUrlCipher;
import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.issue.IssueLink;
import com.ahmadre.hinata.issue.IssueLinkRepository;
import com.ahmadre.hinata.issue.IssueLinkType;
import com.ahmadre.hinata.issue.IssueRepository;
import com.ahmadre.hinata.me.NotificationPreferences;
import com.ahmadre.hinata.common.RelativeDate;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.template.ProjectCopyService;
import com.ahmadre.hinata.template.ProjectTemplateSettings;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.space.Space;
import com.ahmadre.hinata.space.SpaceRepository;
import com.ahmadre.hinata.team.ProjectAccess;
import com.ahmadre.hinata.team.Team;
import com.ahmadre.hinata.team.TeamMembership;
import com.ahmadre.hinata.team.TeamRepository;
import com.ahmadre.hinata.team.TeamRole;
import com.ahmadre.hinata.timetracking.WorkItem;
import com.ahmadre.hinata.timetracking.WorkItemRepository;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.user.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Seeds a realistic, English demo workspace for a fresh local dev cluster so
 * every developer gets the same populated environment to click through and to
 * capture marketing / store screenshots against.
 *
 * <p>Enabled with {@code hinata.demo.seed=true} (env {@code HINATA_DEMO_SEED=true}).
 * Idempotent: it does nothing once any project exists, so it is safe to leave on.
 * It also completes first-run setup (organization + admin) when needed, so a
 * brand-new database becomes immediately login-ready.</p>
 *
 * <p>For repeatable tests, set {@code hinata.demo.reset=true}
 * (env {@code HINATA_DEMO_RESET=true}) to wipe the workspace and re-seed the same
 * deterministic dataset on every boot.</p>
 *
 * <p>Under the {@code prod} profile it runs only together with the {@code demo} profile, the
 * review instance the app stores send their reviewers to: {@code HINATA_DEMO_SEED=true} leaking
 * into a prod environment does nothing on its own. With {@code demo} the seeder writes only into an
 * empty database or one it marked before ({@link DemoMarker}), adds the review accounts and the
 * moderation content ({@link DemoReviewSeed}), and the workspace is rebuilt on a schedule
 * ({@link DemoReset}) instead of on every start.</p>
 *
 * <p>Login after seeding, locally: {@code admin} / {@code hinata-demo-2026} (admin). Under
 * {@code prod} the passwords come from the configuration ({@link DemoPasswords}).</p>
 */
@Slf4j
@Component
@Profile("!prod | demo")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "hinata.demo.seed", havingValue = "true")
public class DemoSeeder {

	/** Shared password for every demo account (>= UserService.MIN_PASSWORD_LENGTH). */
	public static final String DEMO_PASSWORD = "hinata-demo-2026";

	private final HinataProperties properties;
	private final SettingsService settings;
	private final UserService userService;
	private final UserRepository users;
	private final ProjectRepository projects;
	private final AgileBoardRepository boards;
	private final SprintRepository sprints;
	private final IssueRepository issues;
	private final IssueLinkRepository issueLinks;
	private final WorkItemRepository workItems;
	private final TeamRepository teams;
	private final ArticleRepository articleRepo;
	private final RichTextService richText;
	private final SpaceRepository spaceRepo;
	private final MongoTemplate mongo;
	private final GitService gitService;
	private final GitDevInfoRepository gitDevInfos;
	/** Calendar addresses are only ever stored encrypted, the demo's as well. */
	private final IcsUrlCipher icsCipher;
	/** The two halves of HIN-120 the seeder needs: whether the module is on, and the copy. */
	private final ProjectTemplateSettings templates;
	private final ProjectCopyService copies;
	/** Whether shift planning is on, asked by flag name: the seeder may not call the module. */
	private final com.ahmadre.hinata.common.FeatureFlags flags;
	private final Environment environment;
	private final DemoMarker marker;
	/** Only under the {@code demo} profile. */
	private final ObjectProvider<DemoReviewSeed> reviewSeed;

	/** Whether this is a review instance: the {@code demo} profile is active. */
	private boolean reviewInstance;
	private boolean prod;
	private DemoPasswords passwords;

	private final Map<String, Long> counters = new LinkedHashMap<>();

	/** The module's collections a reset empties, beside the three it names on its own. */
	static final List<String> MODULE_COLLECTIONS = List.of(
			"time_tags", "time_entry_shares", "time_correction_requests", "time_backfill_grants",
			"time_marks", "time_imports", "saved_reports", "calendar_subscriptions", "calendar_events",
			"working_schedules", "time_off", "time_off_requests", "time_off_entitlements",
			"time_off_ledger", "time_off_notices", "time_off_employment", "time_off_proposals",
			"billing_rates", "invoices", "invoice_sequences", "notifications",
			"shift_events", "shifts", "shift_assignments", "shift_user_guards", "shift_series");

	/** Reads the profiles and, under {@code prod}, refuses to start without the configured passwords. */
	@PostConstruct
	void readProfiles() {
		prod = environment.acceptsProfiles(Profiles.of("prod"));
		reviewInstance = environment.acceptsProfiles(Profiles.of("demo"));
		passwords = new DemoPasswords(properties.getDemo(), prod);
		passwords.requireConfigured();
	}

	@EventListener(ApplicationReadyEvent.class)
	public void seed() {
		if (properties.getDemo().isReset()) {
			if (prod) {
				log.warn("[demo] reset=true is ignored under the prod profile; the scheduled reset applies");
			} else {
				log.warn("[demo] reset=true — wiping existing workspace data before re-seeding");
				resetWorkspace();
			}
		}
		if (reviewInstance && !marker.present() && !databaseEmpty()) {
			log.error("[demo] the database holds data and carries no demo mark — not seeding into it");
			return;
		}
		if (projects.count() > 0) {
			log.info("[demo] projects already present — skipping demo seed");
			if (reviewInstance) {
				reviewSeed.ifAvailable(DemoReviewSeed::refresh);
			}
			return;
		}
		seedWorkspace();
	}

	/** Whether nothing a person made is here yet: no account and no project. */
	private boolean databaseEmpty() {
		return users.count() == 0 && projects.count() == 0;
	}

	/** The domain of the seeded addresses. */
	String address(String localPart) {
		String domain = properties.getDemo().getEmailDomain();
		return localPart + "@" + (domain == null || domain.isBlank() ? "hinata.dev" : domain.strip());
	}

	/** Whether this is a review instance, see {@link #reviewInstance}. */
	boolean reviewInstance() {
		return reviewInstance;
	}

	DemoPasswords passwords() {
		return passwords;
	}

	/**
	 * Builds the workspace into a database without projects: on the first start, and after the
	 * scheduled reset emptied it.
	 */
	void seedWorkspace() {
		log.info("[demo] seeding demo workspace …");
		counters.clear();
		// First, so a seed that fails half-way leaves a database the next start still knows as ours.
		marker.seeded(Instant.now());

		// --- people ---------------------------------------------------------
		User admin = ensureAdmin();
		User tomas = person(address("tomas"), "tomas", "Tomáš Horák", "Backend Engineer");
		User lena = person(address("lena"), "lena", "Lena Vogt", "Product Design");
		User amara = person(address("amara"), "amara", "Amara Okafor", "Frontend Engineer");
		User mei = person(address("mei"), "mei", "Mei Lin", "QA Engineer");
		User jonas = person(address("jonas"), "jonas", "Jonas Becker", "DevOps Engineer");
		List<User> everyone = List.of(admin, tomas, lena, amara, mei, jonas);

		// --- projects -------------------------------------------------------
		Project hin = project("HIN", "Hinata Platform",
				"Self-hosted project & issue tracking — the product itself.",
				"#D9A032", admin, everyone);
		Project mob = project("MOB", "Mobile App",
				"Flutter clients for iOS, Android, macOS and the web.",
				"#AEC6F4", amara, List.of(admin, amara, lena, mei));
		Project inf = project("INF", "Infrastructure",
				"Self-host bundle, CI/CD, observability and the deploy story.",
				"#9BE0C7", jonas, List.of(admin, jonas, tomas));

		// --- teams ----------------------------------------------------------
		Team core = team("CORE", "Core Platform", "hexagon", 70, admin,
				List.of(hin, inf), List.of(admin, tomas, jonas));
		Team dsgn = team("DSGN", "Design & Mobile", "palette", 300, lena,
				List.of(mob), List.of(lena, amara, mei));

		// --- scrum board + sprints for HIN ---------------------------------
		AgileBoard board = board(hin, admin);
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		Sprint s22 = sprint(board, "Sprint 22", "Stabilize attachments & SSE sync",
				today.minusDays(35), today.minusDays(21), 36, true);
		Sprint s23 = sprint(board, "Sprint 23", "Teams, project access & search palette",
				today.minusDays(21), today.minusDays(7), 38, true);
		Sprint s24 = sprint(board, "Sprint 24", "Board views v2 & the honey-amber redesign",
				today.minusDays(7), today.plusDays(7), 40, false);
		board.setActiveSprintId(s24.getId());
		boards.save(board);

		// --- issues ---------------------------------------------------------
		seedHinIssues(hin, board, s22, s23, s24, admin, tomas, lena, amara, mei, jonas);
		seedSideIssues(mob, amara, lena, mei, admin);
		seedSideIssues(inf, jonas, tomas, admin, mei);

		// Per-project Git integration: each project links to its OWN repo (mixed
		// providers → exercises provider-adaptive PR/MR) with auto-linked branches,
		// commits, pull/merge requests and builds on a spread of its issues.
		seedGitIntegration(hin, mob, inf, admin, everyone);

		// Wire a spread of issue links so the "Verknüpfte Vorgänge" panel renders
		// real relationships out of the box — and so the timeline has a dependency
		// chain to draw connectors along.
		seedIssueLinks(hin);

		// Give a slice of HIN issues real start/due dates, arranged so the Gantt /
		// Timeline surface shows a critical path, a scheduling conflict and a
		// milestone rather than just bars.
		scheduleTimeline(hin);

		// --- who follows what, and this week's tracked work ------------------
		seedWatchers(hin, mob, inf, admin, tomas, lena, amara, mei, jonas);
		seedTracker(hin, mob, inf, admin, tomas, lena);

		// --- knowledge base (real articles, cross-linked to issues/people) --
		seedKnowledge(core, dsgn, hin, inf, admin, tomas, lena, amara, mei, jonas);

		// --- a template, and a project made from it -------------------------
		// Only where the module is on. Seeded rather than described, because
		// "a deadline four weeks before the event" is a thing people understand
		// in one look at a real project and not in a paragraph.
		seedEventTemplate(admin, everyone);

		// --- security audit log (real, back-dated events) ------------------
		seedAuditLog(admin, tomas, lena, amara, mei, jonas);

		// --- review instance: review accounts, sign-in, moderation content ----
		if (reviewInstance) {
			reviewSeed.ifAvailable(seed -> seed.seed(hin, admin, List.of(tomas, lena, amara, mei, jonas)));
		}

		log.info("[demo] done — {} users, {} projects, {} issues, {} articles",
				users.count(), projects.count(), issues.count(), articleRepo.count());
	}

	/**
	 * Drops every collection the seeder owns and re-opens first-run setup, so the
	 * idempotent guard passes and {@link #seed()} rebuilds a pristine workspace.
	 * Safe because the bean is {@code @Profile("!prod")} — this never runs in prod.
	 */
	private void resetWorkspace() {
		mongo.dropCollection(com.ahmadre.hinata.audit.AuditLog.class);
		mongo.dropCollection(Space.class);
		mongo.dropCollection(Article.class);
		// Emptied, not dropped. Spring Data creates indexes once, at startup, and
		// this runs after that — so a drop takes the indexes with it and nothing
		// puts them back until the next restart. For running_timers that would
		// remove the unique index that is the entire guarantee of one timer per
		// person; for work_items it would remove the five compound indexes the
		// personal list and the timesheet are sorted by, leaving a blocking
		// in-memory sort that fails outright past MongoDB's 32 MB limit.
		//
		// running_timers by name rather than by type, because it belongs to the
		// extended module and the seeder is not allowed to reach into it (see
		// ModuleBoundaryTest). An emptied collection needs no shape.
		mongo.getCollection("work_items").deleteMany(new org.bson.Document());
		mongo.getCollection("running_timers").deleteMany(new org.bson.Document());
		mongo.getCollection("timesheet_approvals").deleteMany(new org.bson.Document());
		// Everything else the module keeps, emptied for the same reason. Each method below that
		// fills one of these returns early when it finds rows, so a reset that left them would
		// re-seed nothing and keep rows that point at people who no longer exist.
		for (String collection : MODULE_COLLECTIONS) {
			mongo.getCollection(collection).deleteMany(new org.bson.Document());
		}
		// The three built-in absence types stay: the module creates them once at startup, and
		// nothing would put them back before the next restart.
		mongo.getCollection("time_off_types").deleteMany(
				new org.bson.Document("systemKey", new org.bson.Document("$exists", false)));
		mongo.dropCollection(GitDevInfo.class);
		mongo.dropCollection(IssueLink.class);
		mongo.dropCollection(Issue.class);
		mongo.dropCollection(Sprint.class);
		mongo.dropCollection(AgileBoard.class);
		mongo.dropCollection(Team.class);
		mongo.dropCollection(Project.class);
		mongo.dropCollection(User.class);
		counters.clear();
		// Re-open setup so ensureAdmin() recreates a clean demo admin.
		ServerSettings s = settings.get();
		s.setSetupCompleted(false);
		settings.save(s);
	}

	// ---- builders ----------------------------------------------------------

	private User ensureAdmin() {
		ServerSettings s = settings.get();
		User admin;
		if (s.isSetupCompleted()) {
			admin = users.findAll().stream().filter(User::isAdmin).findFirst()
					.orElseGet(() -> userService.createLocal(address("admin"), "admin",
							"admin", passwords.admin(), Set.of(Role.ADMIN, Role.ORG_ADMIN, Role.MODERATOR, Role.MEMBER)));
		} else {
			admin = userService.createLocal(address("admin"), "admin", "admin",
					passwords.admin(), Set.of(Role.ADMIN, Role.ORG_ADMIN, Role.MODERATOR, Role.MEMBER));
			s.setOrganizationName("Hinata");
			s.setSetupCompleted(true);
			settings.save(s);
		}
		admin.setTitle("Maintainer");
		applyAccountDefaults(admin);
		return users.save(admin);
	}

	private User person(String email, String username, String displayName, String title) {
		User u = userService.createLocal(email, username, displayName, passwords.persona(),
				Set.of(Role.MEMBER));
		u.setTitle(title);
		applyAccountDefaults(u);
		return users.save(u);
	}

	/**
	 * Stamps the self-service account fields the {@code /me} surface reads, so
	 * demo accounts render as fully-onboarded, verified members (not still-pending
	 * invites): verified email, a sensible password-change / join date, and the
	 * default notification matrix. 2FA is intentionally left off so the demo login
	 * ({@code admin / } {@value #DEMO_PASSWORD}) stays single-step.
	 */
	void applyAccountDefaults(User u) {
		Instant joined = u.getCreatedAt() != null ? u.getCreatedAt() : Instant.now();
		u.setEmailVerified(true);
		u.setJoinedAt(joined);
		u.setPasswordChangedAt(joined);
		if (u.getNotificationPreferences() == null) {
			u.setNotificationPreferences(NotificationPreferences.defaults());
		}
		if (reviewInstance) {
			// The seeded addresses take no mail on a review instance; the bell and push still work.
			u.getNotificationPreferences().setEmailEnabled(false);
		}
	}

	private Project project(String key, String name, String description, String color,
			User lead, List<User> members) {
		List<String> memberIds = members.stream().map(User::getId).toList();
		Project p = Project.builder()
				.key(key)
				.name(name)
				.description(description)
				.color(color)
				.leadId(lead.getId())
				.leadIds(new ArrayList<>(List.of(lead.getId())))
				.memberIds(new ArrayList<>(memberIds))
				.labels(new ArrayList<>(List.of(
						Project.Label.builder().id(Project.newId()).name("design").hue(300).build(),
						Project.Label.builder().id(Project.newId()).name("performance").hue(70).build(),
						Project.Label.builder().id(Project.newId()).name("security").hue(15).build(),
						Project.Label.builder().id(Project.newId()).name("good-first-issue").hue(155).build())))
				.build();
		return projects.save(p);
	}

	private Team team(String key, String name, String icon, int hue, User creator,
			List<Project> teamProjects, List<User> members) {
		List<String> projectIds = teamProjects.stream().map(Project::getId).toList();
		List<TeamMembership> memberships = new ArrayList<>();
		for (User u : members) {
			memberships.add(TeamMembership.builder()
					.userId(u.getId())
					.role(u.getId().equals(creator.getId()) ? TeamRole.ADMIN : TeamRole.MEMBER)
					.access(ProjectAccess.all())
					// The demo shows a knowledge base people can read, so its members get
					// the team's pages; a real team opens them on purpose.
					.knowledge(com.ahmadre.hinata.team.KnowledgeAccess.all())
					.build());
		}
		return teams.save(Team.builder()
				.key(key).name(name).icon(icon).colorHue(hue)
				.createdBy(creator.getId())
				.projectIds(new ArrayList<>(projectIds))
				.members(memberships)
				.build());
	}

	private AgileBoard board(Project project, User owner) {
		return boards.save(AgileBoard.builder()
				.name(project.getName() + " Board")
				.type(AgileBoard.Type.SCRUM)
				.projectIds(new ArrayList<>(List.of(project.getId())))
				.ownerId(owner.getId())
				.columns(new ArrayList<>(List.of(
						AgileBoard.Column.builder().name("To Do")
								.states(new ArrayList<>(List.of("Open"))).build(),
						AgileBoard.Column.builder().name("In Progress")
								.states(new ArrayList<>(List.of("In Progress"))).wipLimit(4).build(),
						AgileBoard.Column.builder().name("In Review")
								.states(new ArrayList<>(List.of("In Review"))).wipLimit(3).build(),
						AgileBoard.Column.builder().name("Done")
								.states(new ArrayList<>(List.of("Done"))).build())))
				.build());
	}

	private Sprint sprint(AgileBoard board, String name, String goal,
			LocalDate start, LocalDate end, int capacity, boolean archived) {
		return sprints.save(Sprint.builder()
				.boardId(board.getId())
				.name(name).goal(goal)
				.startDate(start).endDate(end)
				.capacityPoints(capacity)
				.archived(archived)
				.build());
	}

	// ---- issue seeding -----------------------------------------------------

	/** Curated HIN backlog: the dense board/dashboard/sprint/report surface. */
	private void seedHinIssues(Project p, AgileBoard board, Sprint s22, Sprint s23, Sprint s24,
			User admin, User tomas, User lena, User amara, User mei, User jonas) {
		// --- epics: the strategic buckets the work below rolls up into ------
		Issue epicBoard = epic(p, "Agile board redesign v2", lena, 9);
		Issue epicDeploy = epic(p, "Self-host & deployment hardening", jonas, 8);
		Issue epicSearch = epic(p, "Search & navigation", admin, 7);

		// --- active sprint (Sprint 24): in-flight work ---------------------
		Issue boardRedesign = issue(p, "Redesign the agile board with calmer column rhythm",
				Issue.Type.STORY, Issue.Priority.MAJOR, "In Progress", lena, s24, 5, 240, 95,
				List.of("design"), null, 4, epicBoard.getId());
		issue(p, "Card drag introduces 120ms jank on large sprints", Issue.Type.BUG,
				Issue.Priority.CRITICAL, "In Progress", amara, s24, 3, 180, 130,
				List.of("performance"), null, 1, epicBoard.getId());
		issue(p, "Issue detail: inline edit for estimate & spent", Issue.Type.STORY,
				Issue.Priority.NORMAL, "In Progress", admin, s24, 3, 150, 70,
				List.of(), null, 7);
		issue(p, "Adaptive icon clips on Android 13 themed mode", Issue.Type.BUG,
				Issue.Priority.MAJOR, "Open", mei, s24, 2, 90, 0,
				List.of(), -1, 0);
		Issue deployScript = issue(p, "Blue-green deploy script for the self-host bundle",
				Issue.Type.TASK, Issue.Priority.NORMAL, "Open", jonas, s24, 5, 300, 0,
				List.of("security"), null, 0, epicDeploy.getId());
		issue(p, "Sprint header shows wrong remaining capacity", Issue.Type.BUG,
				Issue.Priority.NORMAL, "In Review", tomas, s24, 2, 60, 55,
				List.of(), null, 0, epicBoard.getId());
		issue(p, "People filter on board ignores unassigned column", Issue.Type.BUG,
				Issue.Priority.MINOR, "In Review", amara, s24, 1, 45, 40,
				List.of(), null, 0, epicBoard.getId());
		issue(p, "Backlog ordering should persist across reloads", Issue.Type.TASK,
				Issue.Priority.NORMAL, "Open", admin, s24, 2, 90, 0,
				List.of(), -2, 0);
		issue(p, "Add story-point capacity bar to sprint planning", Issue.Type.STORY,
				Issue.Priority.NORMAL, "Open", lena, s24, 3, 120, 0,
				List.of("design"), null, 0, epicBoard.getId());

		// --- sub-tasks: the granular breakdown of two in-flight stories ----
		// Estimates rather than zeros: a sub-task is where the hours actually go,
		// one of them is booked against in seedTracker, and the issue panel prints
		// "spent of estimate" — against a zero estimate that reads as "1h 30m of 0m".
		subtask(p, "Audit column spacing tokens", lena, "In Review", boardRedesign, 60);
		subtask(p, "Rebuild the column header component", lena, "In Progress", boardRedesign, 180);
		subtask(p, "Migration guide for custom board layouts", amara, "Open", boardRedesign, 90);
		subtask(p, "Write the health-check probe", jonas, "In Progress", deployScript, 120);
		subtask(p, "Document the rollback procedure", jonas, "Open", deployScript, 60);
		// A few more on the admin's plate so the dashboard "Today's focus" fills.
		// The estimates on these three carry the week seedTracker books against
		// them (90, 120 and 195 minutes) without going over. Overrun is a state
		// worth showing, and the resolved work shows it — five issues closed
		// above their estimate — but a board where a dozen open cards read
		// "over" is a seeding accident, not a demo.
		issue(p, "Restore drag-handle focus ring after a drop", Issue.Type.BUG,
				Issue.Priority.CRITICAL, "Open", admin, s24, 2, 120, 0, List.of(), -1, 0);
		issue(p, "Sprint capacity overflow not flagged in header", Issue.Type.BUG,
				Issue.Priority.MAJOR, "Open", admin, s24, 2, 150, 15,
				List.of("performance"), -2, 0);
		issue(p, "Wire the command palette to project quick-switch", Issue.Type.STORY,
				Issue.Priority.MAJOR, "In Progress", admin, s24, 3, 240, 45,
				List.of(), 1, 3, epicSearch.getId());

		// --- resolved this sprint / last 7d (feeds completion + ranking) ---
		resolved(p, "Glass filter popup overflows on narrow windows", Issue.Type.BUG,
				"Done", amara, s24, 2, 60, 60, daysAgo(2));
		resolved(p, "Timeline view: snap drag to day grid", Issue.Type.FEATURE,
				"Done", lena, s24, 3, 150, 140, daysAgo(3));
		resolved(p, "Keyboard shortcut opens the command palette", Issue.Type.FEATURE,
				"Done", admin, s24, 2, 80, 75, daysAgo(1));
		resolved(p, "Fix flaky team-access integration test", Issue.Type.TASK,
				"Done", tomas, s24, 1, 45, 50, daysAgo(4));
		resolved(p, "Empty-state illustration for backlog", Issue.Type.TASK,
				"Done", lena, s24, 1, 40, 35, daysAgo(5));

		// --- Sprint 23 (closed): velocity history --------------------------
		resolved(p, "Per-member project access gating", Issue.Type.FEATURE,
				"Done", tomas, s23, 8, 480, 520, daysAgo(9));
		resolved(p, "Global search & command palette", Issue.Type.FEATURE,
				"Done", admin, s23, 5, 300, 290, daysAgo(10));
		resolved(p, "Colored labels & workflow states editor", Issue.Type.FEATURE,
				"Done", lena, s23, 5, 260, 250, daysAgo(11));
		resolved(p, "Liquid-glass overlays across modals", Issue.Type.FEATURE,
				"Done", amara, s23, 3, 180, 175, daysAgo(12));
		resolved(p, "SSO authz-request store fixes ngrok flow", Issue.Type.BUG,
				"Done", tomas, s23, 3, 150, 160, daysAgo(13));
		resolved(p, "Attachments: presigned S3 URLs + live sync", Issue.Type.FEATURE,
				"Done", jonas, s23, 8, 420, 400, daysAgo(14));

		// --- Sprint 22 (closed): older velocity ----------------------------
		resolved(p, "Issue activity stream & comments", Issue.Type.FEATURE,
				"Done", admin, s22, 5, 300, 310, daysAgo(24));
		resolved(p, "Burndown & velocity report endpoints", Issue.Type.FEATURE,
				"Done", tomas, s22, 5, 280, 270, daysAgo(25));
		resolved(p, "Gantt dependencies & critical path", Issue.Type.FEATURE,
				"Done", amara, s22, 8, 460, 480, daysAgo(27));
		resolved(p, "Theme-aware dark mode tokens", Issue.Type.FEATURE,
				"Done", lena, s22, 3, 160, 150, daysAgo(28));

		// --- backlog (no sprint): future work ------------------------------
		// backlog() derives the estimate from the points (points x 60), so the
		// points are what has to cover the hours seedTracker books here: 7h on
		// the first, 6h30 on the second.
		backlog(p, "Recurring issues & templates", Issue.Type.FEATURE, lena, 8, List.of("design"));
		backlog(p, "Webhooks for issue lifecycle events", Issue.Type.FEATURE, tomas, 8, List.of());
		backlog(p, "Bulk edit from the issues table", Issue.Type.FEATURE, amara, 3, List.of());
		backlog(p, "Audit log export for compliance", Issue.Type.TASK, jonas, 3, List.of("security"));
		backlog(p, "Markdown paste handling in comments", Issue.Type.BUG, mei, 2,
				List.of("good-first-issue"));
		backlog(p, "Saved board filters per user", Issue.Type.FEATURE, admin, 4, List.of());
	}

	/** Lighter, generic fill for the secondary projects. */
	private void seedSideIssues(Project p, User lead, User a, User b, User qa) {
		// This block is seeded once per side project and seedTracker books a week
		// against both copies, so the estimates have to cover the larger of the
		// two: 3h15 on the picker, 6h30 on the offline cache.
		issue(p, "Wire up project picker on the connect screen", Issue.Type.FEATURE,
				Issue.Priority.NORMAL, "In Progress", lead, null, 5, 300, 60, List.of(), null, 2);
		issue(p, "Offline cache for the dashboard", Issue.Type.FEATURE,
				Issue.Priority.NORMAL, "Open", a, null, 8, 480, 0, List.of(), null, 0);
		issue(p, "Crash on rotate during sprint planning", Issue.Type.BUG,
				Issue.Priority.MAJOR, "Open", qa, null, 3, 150, 0, List.of(), -1, 0);
		resolved(p, "Bottom-nav liquid-glass refinement", Issue.Type.FEATURE,
				"Done", a, null, 3, 150, 150, daysAgo(3));
		resolved(p, "Set up release lane in fastlane", Issue.Type.TASK,
				"Done", b, null, 2, 120, 110, daysAgo(6));
		resolved(p, "Pin base images by digest", Issue.Type.TASK,
				"Done", lead, null, 1, 60, 55, daysAgo(8));
		backlog(p, "Localize push notification copy", Issue.Type.TASK, qa, 4, List.of());
		backlog(p, "Add staging environment to CI", Issue.Type.TASK, b, 5, List.of());
	}

	/**
	 * A template for a recurring event, and one project created from it.
	 *
	 * <p>The template carries no dates at all: its issues hold rules — six weeks before, three
	 * weeks before, a week before, three days after — and the project made from it turns those
	 * into days. That pair is the feature in one look, which a paragraph of documentation is not.
	 *
	 * <p>Skipped where the module is off, so an instance that never switches it on does not find
	 * two projects it cannot explain.
	 */
	private void seedEventTemplate(User admin, List<User> everyone) {
		if (!templates.enabled()) {
			return;
		}
		Project template = project("EVENT", "Event (template)",
				"The chain of tasks behind every action day: room, money, posters, posts, the "
						+ "settlement afterwards. Copy it and give the copy a date.",
				"#C9A8F0", admin, everyone);
		template.setTemplate(true);
		projects.save(template);

		Issue prepare = epic(template, "Prepare the event", admin, 100);
		offsetIssue(template, "Book the room", prepare, admin, -6, RelativeDate.Unit.WEEKS,
				RelativeDate.Basis.CALENDAR, 101);
		Issue money = offsetIssue(template, "Apply for the budget", prepare, admin, -5,
				RelativeDate.Unit.WEEKS, RelativeDate.Basis.CALENDAR, 102);
		subtask(template, "Collect the quotes", admin, "Backlog", money, 90);
		subtask(template, "Hand the form in", admin, "Backlog", money, 30);
		offsetIssue(template, "Design the poster", prepare, admin, -4, RelativeDate.Unit.WEEKS,
				RelativeDate.Basis.CALENDAR, 103);
		// Working days, because a print shop is shut at the weekend and this is the one
		// deadline where that difference is the whole point.
		offsetIssue(template, "Send the poster to print", prepare, admin, -7,
				RelativeDate.Unit.DAYS, RelativeDate.Basis.WORKING, 104);
		offsetIssue(template, "Announce it on Instagram", prepare, admin, -1,
				RelativeDate.Unit.WEEKS, RelativeDate.Basis.CALENDAR, 105);
		offsetIssue(template, "Brief the helpers", prepare, admin, -2, RelativeDate.Unit.DAYS,
				RelativeDate.Basis.CALENDAR, 106);
		offsetIssue(template, "Settle the bill", prepare, admin, 3, RelativeDate.Unit.DAYS,
				RelativeDate.Basis.CALENDAR, 107);

		// And the project somebody made from it, five weeks out, so the deadlines on screen are
		// dates a reader can check against the rules above.
		LocalDate event = LocalDate.now(ZoneOffset.UTC).plusWeeks(5);
		copies.copy(template.getId(), new ProjectCopyService.Options(
				"Beers for Queers", "BFQ", event, true, false, true, false, false), admin);
	}

	/**
	 * One template issue: a rule instead of a date, and nobody assigned.
	 *
	 * <p>The assignment is cleared deliberately. A template is a plan waiting to be used, and a
	 * demo that showed every task already owned would be demonstrating the wrong thing — as well
	 * as contradicting what a copy does, which is to leave the names behind.
	 */
	private Issue offsetIssue(Project p, String title, Issue parent, User author, int amount,
			RelativeDate.Unit unit, RelativeDate.Basis basis, int rank) {
		Issue issue = issue(p, title, Issue.Type.TASK, Issue.Priority.NORMAL, "Backlog", author,
				null, 0, 0, 0, List.of(), null, rank, parent.getId());
		issue.setAssigneeId(null);
		issue.setAssigneeIds(new ArrayList<>());
		issue.setDueOffset(new RelativeDate(amount, unit, basis));
		return issues.save(issue);
	}

	// ---- issue helpers -----------------------------------------------------

	private Issue issue(Project p, String title, Issue.Type type, Issue.Priority priority,
			String state, User assignee, Sprint sprint, int points, int estimate, int spent,
			List<String> tags, Integer dueOffsetDays, int rank) {
		return issue(p, title, type, priority, state, assignee, sprint, points, estimate, spent,
				tags, dueOffsetDays, rank, null);
	}

	/** Top-level epic that groups the standard issues seeded under it. */
	private Issue epic(Project p, String title, User assignee, int rank) {
		return issue(p, title, Issue.Type.EPIC, Issue.Priority.MAJOR, "In Progress", assignee,
				null, 0, 0, 0, List.of(), null, rank, null);
	}

	/** Sub-task under a standard [parent] issue (same project, no story points). */
	private void subtask(Project p, String title, User assignee, String state, Issue parent,
			int estimate) {
		issue(p, title, Issue.Type.SUBTASK, Issue.Priority.NORMAL, state, assignee, null,
				0, estimate, 0, List.of(), null, 0, parent.getId());
	}

	private Issue issue(Project p, String title, Issue.Type type, Issue.Priority priority,
			String state, User assignee, Sprint sprint, int points, int estimate, int spent,
			List<String> tags, Integer dueOffsetDays, int rank, String parentId) {
		long number = counters.merge(p.getKey(), 1L, Long::sum);
		LocalDate due = dueOffsetDays == null ? null : LocalDate.now(ZoneOffset.UTC).plusDays(dueOffsetDays);
		Issue i = Issue.builder()
				.projectId(p.getId())
				.numberInProject(number)
				.readableId(p.getKey() + "-" + number)
				.title(title)
				.type(type)
				.priority(priority)
				.state(state)
				.assigneeId(assignee.getId())
				.assigneeIds(new java.util.ArrayList<>(java.util.List.of(assignee.getId())))
				.reporterId(p.getLeadId())
				.parentId(parentId)
				.sprintId(sprint == null ? null : sprint.getId())
				.storyPoints(points)
				.estimateMinutes(estimate)
				.spentMinutes(spent)
				.dueDate(due)
				.tags(new ArrayList<>(tags))
				.rank(rank)
				.build();
		i = issues.save(i);
		bumpCounter(p, number);
		return i;
	}

	private void resolved(Project p, String title, Issue.Type type, String state, User assignee,
			Sprint sprint, int points, int estimate, int spent, Instant resolvedAt) {
		Issue i = issue(p, title, type, Issue.Priority.NORMAL, state, assignee, sprint,
				points, estimate, spent, List.of(), null, 0);
		// Backdate creation a few days before resolution for realistic cycle time.
		Instant created = resolvedAt.minus(4, ChronoUnit.DAYS);
		mongo.updateFirst(Query.query(Criteria.where("_id").is(i.getId())),
				new Update().set("resolvedAt", resolvedAt).set("createdAt", created), Issue.class);
	}

	private void backlog(Project p, String title, Issue.Type type, User assignee, int points,
			List<String> tags) {
		issue(p, title, type, Issue.Priority.NORMAL, "Open", assignee, null,
				points, points * 60, 0, tags, null, 0);
	}

	private void bumpCounter(Project p, long number) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(p.getId())),
				new Update().max("issueCounter", number), Project.class);
	}

	private Instant daysAgo(int days) {
		return LocalDate.now(ZoneOffset.UTC).minusDays(days).atTime(14, 30).toInstant(ZoneOffset.UTC);
	}

	// ---- git integration ---------------------------------------------------

	/**
	 * Links each project to its <em>own</em> repository (mixed providers, so the
	 * Development panel exercises both "PR" and "MR") and seeds auto-linked
	 * branches / commits / pull-or-merge-requests / builds on a spread of each
	 * project's issues. Automation is pre-enabled on the demo projects to show the
	 * wiring; the remaining issues stay unlinked to exercise the empty state.
	 */
	private void seedGitIntegration(Project hin, Project mob, Project inf, User admin, List<User> everyone) {
		// HIN → GitHub (OAuth): branch-created, PR-opened and PR-merged all wired.
		Project hinGit = connectDemo(hin, "github", "hinata-platform", "hinata-app", "oauth",
				userById(everyone, hin.getLeadId(), admin), 9, 2, true, true, true);
		// MOB → GitLab (OAuth): shows "Merge request / MR" everywhere.
		Project mobGit = connectDemo(mob, "gitlab", "hinata-platform", "hinata-mobile", "oauth",
				userById(everyone, mob.getLeadId(), admin), 6, 11, true, true, true);
		// INF → GitHub via URL + access token: only PR-merged automation enabled.
		Project infGit = connectDemo(inf, "github", "hinata-platform", "hinata-infra", "token",
				userById(everyone, inf.getLeadId(), admin), 3, 60, false, false, true);

		seedDevInfoFor(hinGit, everyone);
		seedDevInfoFor(mobGit, everyone);
		seedDevInfoFor(infGit, everyone);
	}

	private Project connectDemo(Project project, String provider, String owner, String repo, String method,
			User connectedBy, int connectedDaysAgo, int syncMinutesAgo,
			boolean branchOn, boolean prOpenedOn, boolean prMergedOn) {
		Project.Automation automation = gitService.defaultAutomation(project);
		automation.getBranchCreated().setOn(branchOn);
		automation.getPrOpened().setOn(prOpenedOn);
		automation.getPrMerged().setOn(prMergedOn);
		Instant now = Instant.now();
		// Re-fetch so we don't write the stale in-memory issueCounter (0) back over
		// the value bumped in the DB while seeding this project's issues.
		Project fresh = projects.findById(project.getId()).orElse(project);
		fresh.setGit(Project.Git.builder()
				.id(Project.newId())
				.provider(provider)
				.owner(owner)
				.repo(repo)
				.defaultBranch("main")
				.connectedBy(connectedBy.getId())
				.connectedAt(now.minus(Duration.ofDays(connectedDaysAgo)))
				.lastSyncAt(now.minus(Duration.ofMinutes(syncMinutesAgo)))
				.method(method)
				.branchTemplate("{key}-{summary}")
				.automation(automation)
				// Demo connections talk to no provider; the token is a placeholder.
				.token(provider + "-demo-token-" + project.getKey())
				.build());
		return projects.save(fresh);
	}

	private void seedDevInfoFor(Project project, List<User> people) {
		boolean gitlab = "gitlab".equals(project.getGit().getProvider());
		List<Issue> pool = issues
				.findByProjectId(project.getId(), PageRequest.of(0, 40, Sort.by("numberInProject")))
				.getContent().stream()
				.filter(i -> i.getType() != Issue.Type.EPIC && i.getType() != Issue.Type.SUBTASK)
				.limit(3)
				.toList();
		Instant now = Instant.now();
		for (int idx = 0; idx < pool.size(); idx++) {
			Issue issue = pool.get(idx);
			String key = issue.getReadableId();
			String branchName = key + "-" + gitSlug(issue.getTitle());
			String authorId = primaryUser(issue, people);
			// idx 0 → open PR, 1 → draft PR, 2 → merged PR (with fewer categories).
			String prState = switch (idx) {
				case 0 -> "OPEN";
				case 1 -> "DRAFT";
				default -> "MERGED";
			};
			String checks = idx == 1 ? "failing" : "passing";

			List<GitDevInfo.Commit> commits = new ArrayList<>();
			commits.add(GitDevInfo.Commit.builder()
					.sha(fakeSha(key, 1)).message(key + " " + issue.getTitle())
					.authorId(authorId).at(now.minus(Duration.ofHours(2))).additions(142).deletions(38)
					.verified(true).build());
			if (idx <= 1) {
				commits.add(GitDevInfo.Commit.builder()
						.sha(fakeSha(key, 2)).message(key + " Add regression coverage and tidy edge cases")
						.authorId(authorId).at(now.minus(Duration.ofHours(6))).additions(64).deletions(12)
						.verified(true).build());
			}
			if (idx == 0 && project.getGit().getAutomation().isSmartCommits()) {
				// A real smart-commit message — parsed by SmartCommitParser / applied by
				// GitService.applySmartCommits on a push webhook (see §5).
				commits.add(GitDevInfo.Commit.builder()
						.sha(fakeSha(key, 3))
						.message(key + " #time 2h 30m #comment Verified against the design redline")
						.authorId(authorId).at(now.minus(Duration.ofHours(9))).additions(22).deletions(9)
						.verified(false).build());
			}

			GitDevInfo.PullRequest pr = GitDevInfo.PullRequest.builder()
					.number((gitlab ? 50 : 120) + idx)
					.title(key + " " + issue.getTitle())
					.state(prState)
					.authorId(authorId)
					.reviewerIds(pickReviewers(authorId, people, idx == 1 ? 0 : (idx == 2 ? 1 : 2)))
					.approvals(idx == 2 ? 2 : (idx == 0 ? 1 : 0))
					.changesRequested(0)
					.comments(idx + 2)
					.sourceBranch(branchName).targetBranch("main")
					.at(now.minus(Duration.ofHours(1L + idx)))
					.checks(checks)
					.build();

			List<GitDevInfo.Branch> branches = new ArrayList<>();
			List<GitDevInfo.Build> builds = new ArrayList<>();
			if (idx <= 1) {
				branches.add(GitDevInfo.Branch.builder()
						.name(branchName).base("main")
						.ahead(idx == 0 ? 6 : 3).behind(idx == 0 ? 2 : 0)
						.updatedAt(now.minus(Duration.ofHours(2L + idx))).authorId(authorId).build());
				builds.add(GitDevInfo.Build.builder()
						.name(gitlab ? "pipeline · test" : "CI · build & test")
						.workflow(gitlab ? ".gitlab-ci.yml" : "ci.yml")
						.branch(branchName)
						.status(checks)
						.duration(idx == 1 ? "3m 09s" : "2m 41s")
						.at(now.minus(Duration.ofHours(1L + idx))).build());
			}

			gitDevInfos.save(GitDevInfo.builder()
					.issueKey(key)
					.projectId(project.getId())
					.branches(branches)
					.commits(commits)
					.prs(new ArrayList<>(List.of(pr)))
					.builds(builds)
					.updatedAt(now)
					.build());
		}
	}

	private static String primaryUser(Issue issue, List<User> people) {
		if (issue.getAssigneeId() != null) {
			return issue.getAssigneeId();
		}
		if (issue.getReporterId() != null) {
			return issue.getReporterId();
		}
		return people.get(0).getId();
	}

	private static List<String> pickReviewers(String authorId, List<User> people, int count) {
		List<String> reviewers = new ArrayList<>();
		for (User u : people) {
			if (reviewers.size() >= count) {
				break;
			}
			if (!u.getId().equals(authorId)) {
				reviewers.add(u.getId());
			}
		}
		return reviewers;
	}

	private static User userById(List<User> people, String id, User fallback) {
		return people.stream().filter(u -> u.getId().equals(id)).findFirst().orElse(fallback);
	}

	/** Branch-name slug: lowercase, non-alphanumerics → '-', first five words. */
	private static String gitSlug(String title) {
		String cleaned = title.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
		String[] words = cleaned.split("-");
		StringBuilder slug = new StringBuilder();
		for (int i = 0; i < words.length && i < 5; i++) {
			if (slug.length() > 0) {
				slug.append('-');
			}
			slug.append(words[i]);
		}
		return slug.toString();
	}

	/** Deterministic, sha-like 7-char hex for a seeded commit. */
	private static String fakeSha(String key, int n) {
		String hex = Integer.toHexString((key + ":" + n).hashCode() & 0x0fffffff);
		while (hex.length() < 7) {
			hex = "0" + hex;
		}
		return hex.substring(0, 7);
	}

	// ---- security audit log ------------------------------------------------

	/**
	 * Seeds a realistic spread of security-audit records so the admin "Audit log"
	 * surface renders real history out of the box. Written straight to Mongo and
	 * back-dated (the live {@code AuditService} path is gated on request context),
	 * mirroring exactly what the instrumented services would have recorded.
	 */
	private void seedAuditLog(User admin, User tomas, User lena, User amara, User mei, User jonas) {
		// hoursAgo, action, severity?, outcome?, actor, target, ip, ua, meta…
		auditEvent(2, AuditAction.LOGIN_SUCCESS, admin, null, "203.0.113.xx.xx",
				"hinata app", "mfa", "totp");
		auditEvent(3, AuditAction.SETTINGS_CHANGED, admin, null, "203.0.113.xx.xx",
				"Chrome", "auditEnabled", "true");
		auditEvent(6, AuditAction.LOGIN_FAILURE, null, null, "198.51.100.xx.xx",
				"Firefox", "reason", "invalidCredentials").setActorLabel("tomas@hinata.dev");
		auditEvent(6, AuditAction.LOGIN_FAILURE, null, null, "198.51.100.xx.xx",
				"Firefox", "reason", "invalidCredentials").setActorLabel("tomas@hinata.dev");
		auditEvent(7, AuditAction.LOGIN_BLOCKED, null, null, "198.51.100.xx.xx",
				"Firefox", "reason", "tooManyAttempts").setActorLabel("tomas@hinata.dev");
		auditEvent(11, AuditAction.LOGIN_SUCCESS, tomas, null, "192.0.2.xx.xx", "Chrome");
		auditEvent(14, AuditAction.TWO_FACTOR_ENABLED, lena, null, "192.0.2.xx.xx", "Safari");
		auditEvent(18, AuditAction.PASSWORD_CHANGED, amara, null, "192.0.2.xx.xx", "hinata app");
		auditEvent(22, AuditAction.USER_ROLE_CHANGED, admin, tomas, "203.0.113.xx.xx",
				"Chrome", "from", "USER", "to", "ADMIN");
		auditEvent(24, AuditAction.USER_INVITED, admin, mei, "203.0.113.xx.xx",
				"Chrome", "role", "MEMBER");
		auditEvent(27, AuditAction.MFA_FAILURE, jonas, null, "192.0.2.xx.xx", "hinata app");
		auditEvent(30, AuditAction.SESSION_REVOKED, jonas, null, "192.0.2.xx.xx",
				"Safari", "scope", "others");
		auditEvent(34, AuditAction.EMAIL_CHANGE_REQUESTED, amara, null, "192.0.2.xx.xx",
				"hinata app", "newEmail", "amara.okafor@hinata.dev");
		auditEvent(38, AuditAction.USER_DEACTIVATED, admin, mei, "203.0.113.xx.xx", "Chrome");
		auditEvent(41, AuditAction.SSO_LOGIN, lena, null, "192.0.2.xx.xx",
				"Chrome", "provider", "OIDC");
		auditEvent(45, AuditAction.DATA_EXPORT_REQUESTED, jonas, null, "192.0.2.xx.xx", "hinata app");
		log.info("[demo] seeded {} audit-log records", mongo.count(new Query(), AuditLog.class));
	}

	/**
	 * Builds, persists and back-dates one {@link AuditLog} record. Trailing
	 * {@code meta} varargs are key/value pairs. Returns the saved entry so the
	 * caller can tweak it (e.g. set an anonymous actor label).
	 */
	private AuditLog auditEvent(int hoursAgo, AuditAction action, User actor, User target,
			String ip, String userAgent, String... meta) {
		Map<String, String> metadata = new LinkedHashMap<>();
		for (int i = 0; i + 1 < meta.length; i += 2) {
			metadata.put(meta[i], meta[i + 1]);
		}
		AuditLog.Outcome outcome = switch (action) {
			case LOGIN_FAILURE, LOGIN_BLOCKED, MFA_FAILURE -> AuditLog.Outcome.FAILURE;
			default -> AuditLog.Outcome.SUCCESS;
		};
		AuditLog entry = AuditLog.builder()
				.action(action)
				.category(action.category())
				.severity(action.defaultSeverity())
				.outcome(outcome)
				.actorId(actor == null ? null : actor.getId())
				.actorLabel(actor == null ? null : actor.getDisplayName())
				.targetId(target == null ? null : target.getId())
				.targetLabel(target == null ? null : target.getDisplayName())
				.ip(ip)
				.userAgent(userAgent)
				.metadata(metadata.isEmpty() ? null : metadata)
				.build();
		AuditLog saved = mongo.save(entry);
		Instant when = Instant.now().minus(hoursAgo, ChronoUnit.HOURS);
		mongo.updateFirst(Query.query(Criteria.where("_id").is(saved.getId())),
				new Update().set("timestamp", when), AuditLog.class);
		saved.setTimestamp(when);
		return saved;
	}

	/** Stagger start/due dates across ~3 weeks for the first dozen HIN issues, then
	 * shape the linked ones into a timeline that shows off every Gantt state —
	 * see {@link #showcaseTimeline}.
	 *
	 * <p>The anchor is the Saturday before the current week, not {@code today - 6}.
	 * The tracked week in {@link #seedTracker} is anchored to this week's Monday,
	 * and a {@code today}-relative anchor slides against it by a day per day: the
	 * same seed run on a Monday and on a Friday puts the same logged hours inside
	 * a bar and four days behind it. Anchored to the week, the two agree on every
	 * day of it. On a Friday run this is the same date {@code today - 6} produced,
	 * so the Gantt page looks unchanged. */
	private void scheduleTimeline(Project p) {
		List<Issue> list = mongo.find(Query.query(Criteria.where("projectId").is(p.getId()))
				.with(Sort.by("numberInProject")).limit(12), Issue.class);
		LocalDate base = LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY).minusDays(2);
		int offset = 0;
		for (Issue i : list) {
			LocalDate start = base.plusDays(offset);
			int points = i.getStoryPoints() == null ? 2 : i.getStoryPoints();
			schedule(i, start, start.plusDays(Math.clamp(points, 2, 6)));
			offset += 2;
		}
		showcaseTimeline(p, base);
	}

	/**
	 * Arranges the linked issues so the Gantt chart demonstrates each of its
	 * states out of the box:
	 *
	 * <ul>
	 * <li>a clean finish-to-start chain (issues 1→2→3 of {@link #standardIssues})
	 * which is also the <b>critical path</b> — the longest run of dependencies;
	 * <li>one deliberate <b>scheduling conflict</b>: the fourth issue starts
	 * before the issue blocking it is finished, so its bar and connector go red;
	 * <li>a <b>milestone</b> — a due-date-only issue, drawn as a diamond;
	 * <li>one legacy {@code dependsOnIds} dependency (no {@link IssueLink}
	 * document), which the chart folds into the same connector layer.
	 * </ul>
	 */
	private void showcaseTimeline(Project p, LocalDate base) {
		List<Issue> chain = standardIssues(p);
		if (chain.size() < 5) return;
		// Finish-to-start: each successor opens the day after its blocker closes.
		schedule(chain.get(0), base, base.plusDays(3));
		schedule(chain.get(1), base.plusDays(4), base.plusDays(8));
		schedule(chain.get(2), base.plusDays(9), base.plusDays(13));
		// …except this one, which overlaps its blocker — the conflict case.
		schedule(chain.get(3), base.plusDays(11), base.plusDays(15));
		// Legacy dependency field, still written by the API and the MCP tools.
		mongo.updateFirst(Query.query(Criteria.where("_id").is(chain.get(4).getId())),
				new Update().set("dependsOnIds", List.of(chain.get(2).getId()))
						.set("startDate", base.plusDays(14))
						.set("dueDate", base.plusDays(18)),
				Issue.class);
		// A deadline rather than a stretch of work: no start date at all. Nothing
		// books time against it in seedTracker — an issue three weeks out with a
		// week of logged hours is the first thing this page makes obvious.
		Issue milestone = chain.get(Math.min(8, chain.size() - 1));
		mongo.updateFirst(Query.query(Criteria.where("_id").is(milestone.getId())),
				new Update().unset("startDate").set("dueDate", base.plusDays(21)), Issue.class);
	}

	private void schedule(Issue issue, LocalDate start, LocalDate due) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(issue.getId())),
				new Update().set("startDate", start).set("dueDate", due), Issue.class);
	}

	/** The project's ordinary issues (no epics, no sub-tasks) by issue number —
	 * the basis both the link seeding and the timeline showcase index into. */
	private List<Issue> standardIssues(Project p) {
		return mongo.find(Query.query(Criteria.where("projectId").is(p.getId())
						.and("type").in(Issue.Type.TASK, Issue.Type.STORY, Issue.Type.BUG,
								Issue.Type.FEATURE))
				.with(Sort.by("numberInProject")), Issue.class);
	}

	/**
	 * Seeds a representative spread of {@link IssueLink}s across the first standard
	 * HIN issues — one of most link types — so the "Verknüpfte Vorgänge" panel and
	 * its grouped inward/outward verbs render real data on first run.
	 */
	private void seedIssueLinks(Project p) {
		List<Issue> standard = standardIssues(p);
		if (standard.size() < 6) return;
		// source "verb" target — stored once, rendered from both ends.
		// 0 → 1 → 2 → 3 is one unbroken chain of blockers, which is what makes the
		// Gantt chart's critical path (and its one conflict) worth looking at.
		link(IssueLinkType.BLOCKS, standard.get(0), standard.get(1));
		link(IssueLinkType.BLOCKS, standard.get(1), standard.get(2));
		link(IssueLinkType.BLOCKS, standard.get(2), standard.get(3));
		link(IssueLinkType.RELATES, standard.get(1), standard.get(4));
		link(IssueLinkType.DUPLICATES, standard.get(5), standard.get(2));
		link(IssueLinkType.TESTS, standard.get(4), standard.get(0));
		if (standard.size() >= 8) {
			link(IssueLinkType.CLONES, standard.get(6), standard.get(7));
			link(IssueLinkType.SPLITS, standard.get(0), standard.get(6));
		}
		log.info("[demo] seeded {} issue links", issueLinks.count());
	}

	private void link(IssueLinkType type, Issue source, Issue target) {
		issueLinks.save(IssueLink.builder()
				.type(type)
				.sourceId(source.getId())
				.targetId(target.getId())
				.build());
	}

	// ---- watching ----------------------------------------------------------

	/**
	 * Subscriptions. A fresh workspace watches nothing, so {@code /watched} — its
	 * own page in the nav's personal group — opens empty for everyone who tries
	 * the demo, and the watcher popover on every issue answers "nobody".
	 *
	 * <p>The admin's set is deliberately mixed: three projects, four states, four
	 * types. The page is for work you follow but do not own, and a column of
	 * identical rows says none of that. The spread is the pick, not the sort:
	 * the page orders by {@code updatedAt} descending, and nothing here can aim
	 * that. Subscribing is an {@code $addToSet} through {@code mongo.updateFirst},
	 * which never touches {@code @LastModifiedDate} — as do the timeline dates and
	 * the resolution backdating — so an issue's {@code updatedAt} is whenever the
	 * repository last saved it, which anything writing through the ordinary API
	 * afterwards moves again. Choose the rows for what they show; the order they
	 * arrive in is not ours.
	 *
	 * <p>The last block subscribes other people to issues the admin does <em>not</em>
	 * follow: a workspace where every watcher is the same account makes the
	 * "who is watching this" panel look broken.
	 *
	 * <p>Everyone named here is a member of the project they watch. Watching goes
	 * through the ordinary access gate in {@code IssueWatchService}, so a
	 * subscriber who cannot see the project is a state the API itself cannot
	 * produce — and the list read is filtered by project visibility anyway, which
	 * would simply drop the row again.
	 */
	private void seedWatchers(Project hin, Project mob, Project inf, User admin, User tomas,
			User lena, User amara, User mei, User jonas) {
		// The two pieces of the active sprint most likely to slip …
		watch(hin, "Redesign the agile board with calmer column rhythm", admin, tomas, mei);
		watch(hin, "Card drag introduces 120ms jank on large sprints", admin, jonas);
		// … one task he depends on but does not own, one waiting on review …
		watch(hin, "Blue-green deploy script for the self-host bundle", admin, tomas);
		watch(hin, "Sprint header shows wrong remaining capacity", admin, amara);
		// … one already closed, so the list is not only open work …
		watch(hin, "Per-member project access gating", admin);
		// … one from the backlog, to hear about it the moment it moves …
		watch(hin, "Recurring issues & templates", admin, amara);
		// … and both side projects, so the page is more than one project deep.
		watch(mob, "Wire up project picker on the connect screen", admin, lena);
		watch(inf, "Offline cache for the dashboard", admin, jonas);

		// Issues the admin does not watch — including two of his own, which is how
		// the watcher panel usually looks: other people following your work.
		watch(hin, "Wire the command palette to project quick-switch", lena, mei);
		watch(hin, "Add story-point capacity bar to sprint planning", amara, mei);
		watch(mob, "Crash on rotate during sprint planning", lena, mei);

		log.info("[demo] seeded watchers on {} issues", mongo.count(
				Query.query(Criteria.where("watcherIds.0").exists(true)), Issue.class));
	}

	/**
	 * Subscribes everyone in {@code watchers} to one issue. {@code $addToSet}
	 * rather than a set of the whole list, so the same issue may be named twice
	 * without the second call dropping the first call's watchers.
	 */
	private void watch(Project p, String title, User... watchers) {
		Issue issue = findIssue(p, title);
		if (issue == null) {
			return;
		}
		List<String> ids = new ArrayList<>();
		for (User u : watchers) {
			ids.add(u.getId());
		}
		mongo.updateFirst(Query.query(Criteria.where("_id").is(issue.getId())),
				new Update().addToSet("watcherIds").each(ids.toArray()), Issue.class);
	}

	// ---- time tracking -----------------------------------------------------

	/**
	 * This week's tracked work. The timesheet groups work items by person
	 * <em>and</em> project, so the rows it draws are exactly the person/project
	 * pairs that logged something. Three people across three projects give it
	 * six rows; the one issue logged by one user this used to seed gave it one,
	 * which is why the page looked broken.
	 *
	 * <p>Roughly 4–5h each per weekday and nothing at the weekend. A tracked day
	 * is not a working day — standups, mail and the half hour that went nowhere
	 * never reach a work item — so eight logged hours a day would read as
	 * invented rather than as a full week.
	 *
	 * <p>Which issue takes which hours is not free either. Work only lands on
	 * issues this week can explain: the ones that came due or were resolved
	 * inside it, the two whose scheduled window reaches into it, and the undated
	 * backlog, sub-task and side-project work. Hours booked against an issue that
	 * starts three weeks out are the first thing a reader notices on the Gantt
	 * page next door. Only two dated issues qualify — {@link #showcaseTimeline}
	 * staggers the rest of the first dozen forward from the same anchor — so
	 * everything else booked here is deliberately an issue with no start date.
	 *
	 * <p>Nothing here goes over its estimate. The issue panel and the board card
	 * both print "spent of estimate" and the Gantt bar fills from the same two
	 * numbers, so a week of hours dropped on top of a seeded estimate is a dozen
	 * cards reading as overrun. Five resolved issues already closed above their
	 * estimate, which is where that state belongs — on work that is finished, not
	 * on every open card at once.
	 */
	private void seedTracker(Project hin, Project mob, Project inf, User admin, User tomas,
			User lena) {
		LocalDate monday = LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY);
		// The activity of every item below is one of the six the log-time sheet
		// offers (work_log_sheet.dart: Development, Testing, Documentation, Design,
		// Meeting, Support). The field takes any string, so a seventh value would
		// be accepted, stored and printed back — an activity the demo shows and
		// nobody can pick, one screen away from the picker itself.

		// --- admin: his own in-flight work, plus reviews in both projects ---
		// The story he is assigned is due inside this week: most of its hours are
		// behind him at the start of it, with one block left near the end.
		track(admin, hin, "Wire the command palette to project quick-switch",
				"Development", monday, 90, 60, 0, 45, 0);
		// Both bugs are already past their due date — their hours sit early in
		// the week, around the deadlines they slipped.
		track(admin, hin, "Sprint capacity overflow not flagged in header",
				"Testing", monday, 60, 60, 0, 0, 0);
		track(admin, hin, "Restore drag-handle focus ring after a drop",
				"Development", monday, 0, 0, 90, 0, 0);
		// A review on Lena's story, not the story: she books the work below, and
		// the two of them together stay inside its 4h estimate, so its Gantt bar
		// keeps a partial fill instead of pinning at the 99% cap.
		track(admin, hin, "Redesign the agile board with calmer column rhythm",
				"Development", monday, 60, 0, 0, 0, 0);
		// Already resolved, and its two blocks add up to exactly the spent time
		// it was seeded with, so closing it left no number to explain.
		track(admin, hin, "Keyboard shortcut opens the command palette",
				"Development", monday, 0, 45, 30, 0, 0);
		// The one thing he chips away at daily — thin cells across a whole row are
		// what a timesheet actually looks like.
		track(admin, hin, "Saved board filters per user",
				"Development", monday, 30, 45, 45, 30, 30);
		// His second row: the mobile project he reviews for rather than builds in.
		track(admin, mob, "Crash on rotate during sprint planning",
				"Testing", monday, 0, 45, 60, 0, 0);
		track(admin, mob, "Wire up project picker on the connect screen",
				"Development", monday, 0, 0, 45, 75, 75);
		track(admin, mob, "Localize push notification copy",
				"Documentation", monday, 0, 0, 0, 90, 120);

		// --- lena: the redesign first, then the feature that follows it ------
		track(lena, hin, "Redesign the agile board with calmer column rhythm",
				"Development", monday, 90, 75, 0, 0, 0);
		// Also resolved: only part of its spent time is logged here and the rest
		// predates the week — the case syncSpent() must not overwrite.
		track(lena, hin, "Timeline view: snap drag to day grid",
				"Development", monday, 90, 0, 0, 0, 0);
		// Her sub-task of the redesign, not the story itself: the story's own hours
		// are the row above, and a sub-task is where a breakdown says the work is.
		// Deliberately not "Add story-point capacity bar to sprint planning" — that
		// one is the Gantt milestone, a deadline three weeks out with no start date
		// at all, and booking this week against it is precisely the thing this
		// method's docstring says a reader notices.
		track(lena, hin, "Rebuild the column header component",
				"Development", monday, 0, 90, 60, 0, 0);
		// The big undated backlog item absorbs the second half of her week — the
		// sprint's own issues are hours of work each, not days.
		track(lena, hin, "Recurring issues & templates",
				"Development", monday, 0, 90, 120, 120, 90);
		track(lena, mob, "Bottom-nav liquid-glass refinement",
				"Development", monday, 150, 0, 0, 0, 0);
		track(lena, mob, "Offline cache for the dashboard",
				"Development", monday, 0, 0, 90, 120, 150);

		// --- tomas: backend work, one review, and the infra project ----------
		track(tomas, hin, "Webhooks for issue lifecycle events",
				"Development", monday, 150, 150, 90, 0, 0);
		// Reviewing Amara's bug: 1h30 against an issue that already carries more
		// spent time than that, which is why syncSpent() leaves its number alone.
		// Wednesday and Thursday, because that bug is the second link of the Gantt
		// chain and its bar opens on the Wednesday.
		track(tomas, hin, "Card drag introduces 120ms jank on large sprints",
				"Testing", monday, 0, 0, 45, 45, 0);
		track(tomas, inf, "Offline cache for the dashboard",
				"Development", monday, 0, 90, 120, 120, 60);
		track(tomas, inf, "Wire up project picker on the connect screen",
				"Development", monday, 60, 0, 0, 60, 60);
		track(tomas, inf, "Add staging environment to CI",
				"Development", monday, 0, 0, 0, 60, 120);

		// --- what the extended module looks like -----------------------------
		// Three entries the 1.x rows above cannot show: two that know the hours
		// they occupied, and one filed under no project at all. Together they are
		// the empty states of the "Time" list — a screenshot of that page with
		// only round durations in it proves nothing about the page.
		timed(admin, hin, "Keyboard shortcut opens the command palette",
				"Pairing on the shortcut registry", "Development", 1, 9, 30, 75,
				List.of("Pairing"));
		timed(admin, hin, "Saved board filters per user",
				"Reviewing the filter serialisation", "Development", 1, 14, 0, 45,
				List.of("Review"));
		unfiled(admin, "Team retro", "Meeting", 1, 16, 0, 60, List.of("Meeting"));
		List<WorkItem> lastWeek = lastWeek(hin, mob, admin, lena);
		timeTags();
		timesheetApprovals(hin, mob, admin, lena);
		availability(admin, tomas, lena);
		absenceManagement(admin, tomas, lena);
		runningTimer(admin, hin);
		savedReport(admin, hin, mob);
		calendarSubscription(admin);
		sharedEntry(admin, tomas, lastWeek);
		billing(hin, admin, tomas, lastWeek);
		shifts(hin, mob, admin);

		syncSpent();
		log.info("[demo] seeded {} work items", workItems.count());
	}

	/**
	 * Working-time patterns, a holiday calendar and two absences, so the calendar and the
	 * timesheet show what capacity looks like (HIN-91).
	 *
	 * <p>Raw documents, like {@link #timeTags()}: availability belongs to the extended module,
	 * and the seeder may not reach into it. Days are stored as UTC midnight, like every day.
	 *
	 * <ul>
	 * <li>Lena works Monday to Thursday. Her Friday, which carries entries above, is a day
	 * without planned hours: the marking beside hours that still count.</li>
	 * <li>Nobody picks a calendar, so the default one applies to everybody.</li>
	 * <li>The calendar follows Germany's statutory holidays and adds Christmas Eve, this year and
	 * the next, as a half day by hand.</li>
	 * <li>Tomas is on vacation next Monday and Tuesday, Lena takes this Thursday afternoon
	 * off.</li>
	 * </ul>
	 */
	private void availability(User admin, User tomas, User lena) {
		if (mongo.getCollection("working_schedules").countDocuments() > 0) {
			return;
		}
		LocalDate monday = LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY);
		java.util.Date now = java.util.Date.from(Instant.now());
		// The platform makes its calendar once setup is done, which the seed did a moment ago; the
		// demo takes that one over. Without it, the demo's own is the platform's, so the start makes
		// no second one. Either way the automatic fill brings the statutory days.
		org.bson.Document platform = mongo.getCollection("holiday_calendars")
				.find(new org.bson.Document("platformDefault", true)).first();
		org.bson.types.ObjectId calendarId = platform != null ? platform.getObjectId("_id")
				: new org.bson.types.ObjectId();
		if (platform == null) {
			mongo.getCollection("holiday_calendars").insertOne(new org.bson.Document()
					.append("_id", calendarId)
					.append("name", "Deutschland")
					.append("region", "Bundesweit")
					.append("defaultCalendar", true)
					.append("rules", "DE")
					.append("platformDefault", true)
					.append("createdBy", admin.getId())
					.append("createdAt", now)
					.append("updatedAt", now));
		}
		for (int year = monday.getYear(); year <= monday.getYear() + 1; year++) {
			holiday(calendarId, LocalDate.of(year, 12, 24), "Heiligabend", true, now);
		}
		mongo.getCollection("working_schedules").insertOne(new org.bson.Document()
				.append("userId", lena.getId())
				.append("validFrom", utcDay(monday.minusWeeks(4)))
				.append("minutesPerWeekday", List.of(480, 480, 480, 480, 0, 0, 0))
				.append("createdBy", lena.getId())
				.append("createdAt", now));
		mongo.getCollection("time_off").insertOne(new org.bson.Document()
				.append("userId", tomas.getId())
				.append("type", "VACATION")
				.append("from", utcDay(monday.plusWeeks(1)))
				.append("to", utcDay(monday.plusWeeks(1).plusDays(1)))
				.append("createdBy", tomas.getId())
				.append("createdAt", now));
		mongo.getCollection("time_off").insertOne(new org.bson.Document()
				.append("userId", lena.getId())
				.append("type", "OTHER")
				.append("from", utcDay(monday.plusDays(3)))
				.append("to", utcDay(monday.plusDays(3)))
				.append("halfDay", true)
				.append("createdBy", lena.getId())
				.append("createdAt", now));
	}

	/**
	 * Absence types beyond the three built-in ones, a granted year for two people, and the
	 * bookings behind it, so the balance cards have something to show (HIN-116).
	 *
	 * <p>Raw documents like {@link #availability}: absence management is its own module and the
	 * seeder may not reach into it. It runs on {@code ApplicationReadyEvent}, after every
	 * {@code ApplicationRunner}, so the module has already created its system types by now — and
	 * if it has not, because the flag is off, there is nothing here to seed and this returns.
	 *
	 * <ul>
	 * <li>A fourth type, five training days a year, to show a catalogue with more than the
	 * built-ins in it.</li>
	 * <li>Tomas and Lena are granted this year's vacation. Lena joined in July, so hers is five
	 * twelfths — the part-year case § 5 BUrlG describes, visible on the screen.</li>
	 * <li>One correction with a reason, because a balance that only ever accrues does not show
	 * what the journal is for.</li>
	 * </ul>
	 */
	private void absenceManagement(User admin, User tomas, User lena) {
		org.bson.Document vacation = mongo.getCollection("time_off_types")
				.find(new org.bson.Document("key", "vacation")).first();
		if (vacation == null || mongo.getCollection("time_off_entitlements").countDocuments() > 0) {
			return;
		}
		Object vacationId = vacation.get("_id");
		java.util.Date now = java.util.Date.from(Instant.now());
		int year = LocalDate.now(ZoneOffset.UTC).getYear();
		LocalDate lenaJoined = LocalDate.of(year, 7, 15);

		mongo.getCollection("time_off_types").insertOne(new org.bson.Document()
				.append("key", "training")
				.append("name", "Fortbildung")
				.append("icon", "graduation-cap")
				.append("hue", 265)
				.append("kind", "TRAINING")
				.append("paid", true)
				.append("countsAgainstBalance", true)
				.append("unlimited", false)
				.append("approvalRequired", true)
				.append("approverRule", "TEAM_LEAD")
				.append("halfDaysAllowed", true)
				.append("accrual", "ANNUAL")
				.append("allowanceMilliDays", 5_000)
				.append("carryover", "NONE")
				.append("visibility", "SELF_ONLY")
				.append("active", true)
				.append("createdBy", admin.getId())
				.append("createdAt", now)
				.append("updatedAt", now));

		mongo.getCollection("time_off_employment").insertOne(new org.bson.Document()
				.append("userId", lena.getId())
				.append("hiredOn", utcDay(lenaJoined))
				.append("updatedBy", admin.getId())
				.append("updatedAt", now));

		// Twenty days for a full year; five twelfths of it for somebody who joined in July, which
		// § 5 Abs. 2 BUrlG leaves as 8.333 rather than rounding down.
		grantDemoYear(tomas, vacationId, year, 20_000, 20_000, admin, now);
		grantDemoYear(lena, vacationId, year, 20_000, 8_333, admin, now);

		mongo.getCollection("time_off_ledger").insertOne(new org.bson.Document()
				.append("userId", tomas.getId())
				.append("typeId", String.valueOf(vacationId))
				.append("year", year)
				.append("kind", "ADJUSTMENT")
				.append("milliDays", 2_000)
				.append("effectiveOn", utcDay(LocalDate.of(year, 3, 1)))
				.append("reason", "Zusatzurlaub laut Betriebsvereinbarung")
				.append("actorId", admin.getId())
				.append("createdAt", now));

		// HIN-119: last year's leftover carried into this one, once with the notice that lets it
		// lapse on 31 March and once without — the second is what the keeper's "not told yet"
		// list and the person's expiry card are for.
		carriedDemo(tomas, vacationId, year, 3_000, true, admin, now);
		carriedDemo(lena, vacationId, year, 2_000, false, admin, now);

		absenceRequests(admin, tomas, lena, vacationId, year, now);
	}

	/**
	 * Last year granted, [milliDays] of it carried into [year] the way the yearly run books it, and
	 * — when [noticed] — the annual notice that went out on 1 October (HIN-119).
	 */
	private void carriedDemo(User person, Object typeId, int year, int milliDays, boolean noticed, User admin,
			java.util.Date now) {
		grantDemoYear(person, typeId, year - 1, 20_000, 20_000, admin, now);
		String type = String.valueOf(typeId);
		mongo.getCollection("time_off_ledger").insertOne(new org.bson.Document()
				.append("userId", person.getId()).append("typeId", type).append("year", year - 1)
				.append("kind", "BOOKED").append("milliDays", -(20_000 - milliDays))
				.append("effectiveOn", utcDay(LocalDate.of(year - 1, 8, 3))).append("createdAt", now));
		mongo.getCollection("time_off_ledger").insertOne(new org.bson.Document()
				.append("userId", person.getId()).append("typeId", type).append("year", year - 1)
				.append("kind", "CARRYOVER_OUT").append("milliDays", -milliDays)
				.append("effectiveOn", utcDay(LocalDate.of(year - 1, 12, 31)))
				.append("runKey", "carry-out:" + person.getId() + ":" + type + ":" + (year - 1))
				.append("createdAt", now));
		mongo.getCollection("time_off_ledger").insertOne(new org.bson.Document()
				.append("userId", person.getId()).append("typeId", type).append("year", year)
				.append("kind", "CARRYOVER_IN").append("milliDays", milliDays)
				.append("effectiveOn", utcDay(LocalDate.of(year, 1, 1))).append("originYear", year - 1)
				.append("runKey", "carry-in:" + person.getId() + ":" + type + ":" + year)
				.append("createdAt", now));
		if (noticed) {
			mongo.getCollection("time_off_notices").insertOne(new org.bson.Document()
					.append("userId", person.getId()).append("typeId", type).append("year", year - 1)
					.append("kind", "ANNUAL").append("remainingMilliDays", milliDays)
					.append("expiresOn", utcDay(LocalDate.of(year, 3, 31)))
					.append("sentAt", java.util.Date.from(LocalDate.of(year - 1, 10, 1).atTime(8, 0)
							.toInstant(ZoneOffset.UTC)))
					.append("runKey", "notice:ANNUAL:" + person.getId() + ":" + type + ":" + (year - 1)));
		}
	}

	/**
	 * Three requests in three states, one of them with a stand-in (HIN-117).
	 *
	 * <p>One waiting, so the inbox has something in it; one approved, so an absence and a booking
	 * have a request behind them; one rejected with its reason, because a screen that only ever
	 * shows yes never shows what § 7 Abs. 1 BUrlG asks a no to carry.
	 *
	 * <p>The approved one writes the absence and the booking itself, the way approving would —
	 * this module's service is not reachable from here, and a demo with a request pointing at
	 * nothing would teach the wrong shape.
	 */
	private void absenceRequests(User admin, User tomas, User lena, Object vacationId, int year,
			java.util.Date now) {
		LocalDate nextMonday = LocalDate.now(ZoneOffset.UTC).with(
				java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.MONDAY));

		absenceRequest(tomas, admin, vacationId, nextMonday.plusWeeks(3), nextMonday.plusWeeks(3).plusDays(4),
				5_000, "SUBMITTED", "Familienbesuch", lena.getId(), null, null, now);

		String approvedId = new org.bson.types.ObjectId().toHexString();
		String absenceId = new org.bson.types.ObjectId().toHexString();
		String bookingId = new org.bson.types.ObjectId().toHexString();
		mongo.getCollection("time_off").insertOne(new org.bson.Document()
				.append("_id", new org.bson.types.ObjectId(absenceId))
				.append("userId", lena.getId())
				.append("type", "VACATION")
				.append("typeId", String.valueOf(vacationId))
				.append("from", utcDay(nextMonday.plusWeeks(6)))
				.append("to", utcDay(nextMonday.plusWeeks(6).plusDays(2)))
				.append("createdBy", admin.getId())
				.append("createdAt", now));
		mongo.getCollection("time_off_ledger").insertOne(new org.bson.Document()
				.append("_id", new org.bson.types.ObjectId(bookingId))
				.append("userId", lena.getId())
				.append("typeId", String.valueOf(vacationId))
				.append("year", year)
				.append("kind", "BOOKED")
				.append("milliDays", -3_000)
				.append("effectiveOn", utcDay(nextMonday.plusWeeks(6)))
				.append("refId", approvedId)
				.append("actorId", admin.getId())
				.append("createdAt", now));
		absenceRequest(lena, admin, vacationId, nextMonday.plusWeeks(6), nextMonday.plusWeeks(6).plusDays(2),
				3_000, "APPROVED", null, null, absenceId, bookingId, now, approvedId);

		absenceRequest(tomas, admin, vacationId, nextMonday.plusWeeks(1), nextMonday.plusWeeks(1).plusDays(4),
				5_000, "REJECTED", null, null, null, null, now);
	}

	private void absenceRequest(User person, User decider, Object typeId, LocalDate from, LocalDate to,
			int milliDays, String status, String note, String substituteId, String absenceId,
			String ledgerId, java.util.Date now) {
		absenceRequest(person, decider, typeId, from, to, milliDays, status, note, substituteId,
				absenceId, ledgerId, now, new org.bson.types.ObjectId().toHexString());
	}

	private void absenceRequest(User person, User decider, Object typeId, LocalDate from, LocalDate to,
			int milliDays, String status, String note, String substituteId, String absenceId,
			String ledgerId, java.util.Date now, String id) {
		boolean decided = !"SUBMITTED".equals(status);
		org.bson.Document request = new org.bson.Document()
				.append("_id", new org.bson.types.ObjectId(id))
				.append("userId", person.getId())
				.append("typeId", String.valueOf(typeId))
				.append("from", utcDay(from))
				.append("to", utcDay(to))
				.append("firstDayMilliDays", 1_000)
				.append("lastDayMilliDays", 1_000)
				.append("milliDays", milliDays)
				.append("workingDays", milliDays / 1_000)
				.append("holidays", 0)
				.append("status", status)
				.append("approverIds", List.of(decider.getId()))
				.append("history", List.of(new org.bson.Document()
						.append("at", now).append("by", person.getId()).append("to", "SUBMITTED")))
				.append("version", 0L)
				.append("createdAt", now)
				.append("updatedAt", now);
		if (note != null) {
			request.append("note", note);
		}
		if (substituteId != null) {
			request.append("substituteId", substituteId);
		}
		if (decided) {
			request.append("decidedBy", decider.getId()).append("decidedAt", now);
		}
		if ("REJECTED".equals(status)) {
			request.append("decisionNote", "In dieser Woche ist bereits die halbe Gruppe unterwegs.");
		}
		if (absenceId != null) {
			request.append("timeOffId", absenceId);
		}
		if (ledgerId != null) {
			request.append("ledgerId", ledgerId);
		}
		mongo.getCollection("time_off_requests").insertOne(request);
	}

	/**
	 * Last week as a timer leaves it: entries that know their start and end, so the calendar shows
	 * blocks on two weeks rather than one (HIN-98). Lena's afternoon on the redesign is billable,
	 * and so are the admin's mornings on HIN, which is what the invoice draft below is made of.
	 *
	 * <p>Last week, not this one: this week is the 1.x rows above and stays the week the timesheet
	 * opens on.
	 */
	private List<WorkItem> lastWeek(Project hin, Project mob, User admin, User lena) {
		LocalDate monday = LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY).minusWeeks(1);
		List<WorkItem> saved = new ArrayList<>();
		String[][] adminWeek = {
				{ "Wire the command palette to project quick-switch", "Palette ranking and recents" },
				{ "Saved board filters per user", "Filter chips on the board header" },
				{ "Sprint capacity overflow not flagged in header", "Reproducing the overflow" },
				{ "Wire the command palette to project quick-switch", "Keyboard navigation in the list" },
				{ "Saved board filters per user", "Persisting filters per person" },
		};
		for (int day = 0; day < adminWeek.length; day++) {
			WorkItem morning = timedOn(admin, hin, adminWeek[day][0], adminWeek[day][1], "Development",
					monday.plusDays(day), 8, 30, 150, List.of(), true);
			if (morning != null) {
				saved.add(morning);
			}
			timedOn(admin, hin, "Keyboard shortcut opens the command palette", "Code review", "Development",
					monday.plusDays(day), 13, 0, 45, List.of("Review"), false);
		}
		timedOn(admin, mob, "Crash on rotate during sprint planning", "Pairing on the rotation crash",
				"Testing", monday.plusDays(2), 15, 0, 90, List.of("Pairing"), false);
		unfiledOn(admin, "Sprint planning", monday, 10, 0, 60);
		unfiledOn(admin, "Team retro", monday.plusDays(4), 16, 0, 60);
		for (int day = 0; day < 4; day++) {
			timedOn(lena, hin, "Redesign the agile board with calmer column rhythm",
					"Column rhythm, round " + (day + 1), "Development", monday.plusDays(day), 9, 0, 180,
					List.of(), day % 2 == 0);
			timedOn(lena, mob, "Bottom-nav liquid-glass refinement", "Glass tab bar states", "Development",
					monday.plusDays(day), 13, 30, 120, List.of("Pairing"), false);
		}
		return saved;
	}

	/** {@link #timed} on a given day, billable or not; null when the issue was renamed. */
	private WorkItem timedOn(User user, Project p, String title, String description, String activity,
			LocalDate day, int hour, int minute, int minutes, List<String> tags, boolean billable) {
		Issue issue = findIssue(p, title);
		if (issue == null) {
			return null;
		}
		return saveTimed(user, p.getId(), issue.getId(), description, activity, day, hour, minute,
				minutes, WorkItem.Source.TIMER, tags, billable);
	}

	private void unfiledOn(User user, String description, LocalDate day, int hour, int minute,
			int minutes) {
		saveTimed(user, null, null, description, "Meeting", day, hour, minute, minutes,
				WorkItem.Source.APP, List.of("Meeting"), false);
	}

	/**
	 * A stopwatch the admin started twenty minutes ago, so the timer bar, the focus screen and
	 * every screenshot taken as the admin show a timer that runs. A raw document, like the rest of
	 * the module's data here; {@code userId} carries the unique index, so a second seed cannot
	 * start a second one.
	 */
	private void runningTimer(User admin, Project hin) {
		Issue issue = findIssue(hin, "Wire the command palette to project quick-switch");
		if (issue == null || mongo.getCollection("running_timers")
				.countDocuments(new org.bson.Document("userId", admin.getId())) > 0) {
			return;
		}
		mongo.getCollection("running_timers").insertOne(new org.bson.Document()
				.append("userId", admin.getId())
				.append("startedAt", java.util.Date.from(Instant.now().minus(Duration.ofMinutes(20))))
				.append("projectId", hin.getId())
				.append("issueId", issue.getId())
				.append("description", "Recents in the quick switcher")
				.append("activityType", "Development")
				.append("tags", List.of())
				.append("billable", false)
				.append("mode", "STOPWATCH"));
	}

	/** One saved report, so the "Saved" tab has a row: this week, by project, as bars. */
	private void savedReport(User admin, Project hin, Project mob) {
		if (mongo.getCollection("saved_reports").countDocuments() > 0) {
			return;
		}
		java.util.Date now = java.util.Date.from(Instant.now());
		mongo.getCollection("saved_reports").insertOne(new org.bson.Document()
				.append("ownerId", admin.getId())
				.append("name", "Product work this week")
				.append("config", new org.bson.Document()
						.append("range", "THIS_WEEK")
						.append("projectIds", List.of(hin.getId(), mob.getId()))
						.append("userIds", List.of())
						.append("teamIds", List.of())
						.append("tags", List.of())
						.append("activities", List.of())
						.append("groupBy", "PROJECT")
						.append("chart", "BAR"))
				.append("createdAt", now)
				.append("updatedAt", now));
	}

	/**
	 * A calendar the admin subscribed to, with this week's meetings in it, so the calendar layer
	 * and "not taken over yet" have something to show (HIN-94).
	 *
	 * <p>The feed is a fixture: the events are written here and the seed needs no network. The
	 * address is a placeholder, so the first scheduled read about half an hour later reports it
	 * as unreachable and keeps the events, which is what a broken feed looks like. Skipped
	 * without {@code HINATA_ICS_SECRET}, because the address is only ever stored encrypted.
	 */
	private void calendarSubscription(User admin) {
		if (!icsCipher.isConfigured() || mongo.getCollection("calendar_subscriptions").countDocuments() > 0) {
			return;
		}
		org.bson.types.ObjectId id = new org.bson.types.ObjectId();
		String url = "https://calendar.example.com/team.ics";
		java.util.Date now = java.util.Date.from(Instant.now());
		mongo.getCollection("calendar_subscriptions").insertOne(new org.bson.Document()
				.append("_id", id)
				.append("userId", admin.getId())
				.append("name", "Team calendar")
				.append("color", "#6C8CD5")
				// The binding CalendarSync decrypts with: the module's prefix and the record's id.
				.append("encryptedUrl", icsCipher.encrypt(url, "calendar-subscription:" + id.toHexString()))
				.append("hostMasked", "calendar.example.com")
				.append("enabled", true)
				.append("lastStatus", "OK")
				.append("lastFetchedAt", now)
				.append("failures", 0)
				.append("eventCount", 8)
				.append("createdAt", now)
				.append("updatedAt", now));
		LocalDate monday = LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY);
		Object[][] meetings = {
				{ 0, 9, 0, 15, "Daily stand-up" }, { 1, 9, 0, 15, "Daily stand-up" },
				{ 2, 9, 0, 15, "Daily stand-up" }, { 3, 9, 0, 15, "Daily stand-up" },
				{ 4, 9, 0, 15, "Daily stand-up" }, { 1, 14, 0, 60, "Design review" },
				{ 3, 11, 0, 45, "Customer call" }, { 4, 15, 0, 60, "Sprint review" },
		};
		for (Object[] m : meetings) {
			Instant start = monday.plusDays((int) m[0]).atTime((int) m[1], (int) m[2]).toInstant(ZoneOffset.UTC);
			String uid = "demo-" + m[4].toString().toLowerCase(java.util.Locale.ROOT).replace(' ', '-')
					+ "-" + m[0] + "@example.com";
			mongo.getCollection("calendar_events").insertOne(new org.bson.Document()
					.append("subscriptionId", id.toHexString())
					.append("userId", admin.getId())
					.append("uid", uid)
					.append("startsAt", java.util.Date.from(start))
					.append("endsAt", java.util.Date.from(start.plus(Duration.ofMinutes((int) m[3]))))
					.append("timezone", "UTC")
					.append("summary", m[4])
					.append("allDay", false)
					.append("free", false)
					.append("status", "CONFIRMED")
					.append("digest", uid));
		}
	}

	/** The admin offers Tomas a copy of last Monday's review entry; it waits in Tomas's inbox (HIN-95). */
	private void sharedEntry(User admin, User tomas, List<WorkItem> lastWeek) {
		if (lastWeek.isEmpty() || mongo.getCollection("time_entry_shares").countDocuments() > 0) {
			return;
		}
		WorkItem entry = lastWeek.get(0);
		mongo.getCollection("time_entry_shares").insertOne(new org.bson.Document()
				.append("entryId", entry.getId())
				.append("fromUserId", admin.getId())
				.append("toUserId", tomas.getId())
				.append("projectId", entry.getProjectId())
				.append("status", "PENDING")
				.append("createdAt", java.util.Date.from(Instant.now()))
				.append("entry", new org.bson.Document()
						.append("issueId", entry.getIssueId())
						.append("date", utcDay(entry.getDate()))
						.append("durationMinutes", entry.getDurationMinutes())
						.append("startedAt", java.util.Date.from(entry.getStartedAt()))
						.append("endedAt", java.util.Date.from(entry.getEndedAt()))
						.append("activityType", entry.getActivityType())
						.append("description", entry.getDescription())
						.append("billable", entry.isBillable())
						.append("tags", List.of())));
	}

	/**
	 * Rates and a draft invoice, only where billing is switched on (HIN-96).
	 *
	 * <p>A default revenue rate, a higher one on HIN and a cost rate, so the money reports show
	 * revenue, cost and margin. The draft covers last week's billable mornings: a draft locks
	 * nothing, so every entry it names stays editable, which is what makes it safe to seed.
	 */
	private void billing(Project hin, User admin, User tomas, List<WorkItem> lastWeek) {
		if (!billingEnabled() || mongo.getCollection("billing_rates").countDocuments() > 0) {
			return;
		}
		String currency = currency();
		java.util.Date now = java.util.Date.from(Instant.now());
		LocalDate from = LocalDate.now(ZoneOffset.UTC).withDayOfYear(1);
		rate("BILLABLE", "DEFAULT", null, null, 9_500, currency, from, admin, now);
		rate("BILLABLE", "PROJECT", hin.getId(), hin.getId(), 11_000, currency, from, admin, now);
		rate("COST", "DEFAULT", null, null, 6_000, currency, from, admin, now);
		if (lastWeek.isEmpty()) {
			return;
		}
		long minutes = lastWeek.stream().mapToLong(WorkItem::getDurationMinutes).sum();
		long rate = 11_000;
		long net = minutes * rate / 60;
		long tax = net * 1_900 / 10_000;
		LocalDate periodFrom = lastWeek.get(0).getDate();
		LocalDate periodTo = lastWeek.get(lastWeek.size() - 1).getDate();
		mongo.getCollection("invoices").insertOne(new org.bson.Document()
				.append("kind", "INVOICE")
				.append("projectId", hin.getId())
				.append("periodFrom", utcDay(periodFrom))
				.append("periodTo", utcDay(periodTo))
				.append("status", "DRAFT")
				.append("grouping", "PROJECT")
				.append("currency", currency)
				.append("language", "en")
				.append("recipient", new org.bson.Document()
						.append("name", "Example Customer GmbH")
						.append("address", "Musterstraße 1\n10115 Berlin"))
				.append("taxBasisPoints", 1_900)
				.append("notes", "Development of the command palette and saved filters.")
				.append("lines", List.of(new org.bson.Document()
						.append("id", new org.bson.types.ObjectId().toHexString())
						.append("description", hin.getName())
						.append("groupKey", hin.getId())
						.append("entryIds", lastWeek.stream().map(WorkItem::getId).toList())
						.append("minutes", minutes)
						.append("rateCents", rate)
						.append("amountCents", net)
						.append("unrated", false)))
				.append("totals", new org.bson.Document()
						.append("minutes", minutes)
						.append("netCents", net)
						.append("taxCents", tax)
						.append("grossCents", net + tax))
				.append("createdBy", admin.getId())
				.append("createdAt", now)
				.append("updatedBy", admin.getId())
				.append("updatedAt", now)
				.append("version", 0L));
	}

	private void rate(String kind, String scope, String scopeId, String projectId, long cents,
			String currency, LocalDate from, User admin, java.util.Date now) {
		org.bson.Document rate = new org.bson.Document()
				.append("kind", kind)
				.append("scope", scope)
				.append("amountCents", cents)
				.append("currency", currency)
				.append("validFrom", utcDay(from))
				.append("createdBy", admin.getId())
				.append("createdAt", now)
				.append("version", 0L);
		if (scopeId != null) {
			rate.append("scopeId", scopeId);
		}
		if (projectId != null) {
			rate.append("projectId", projectId);
		}
		mongo.getCollection("billing_rates").insertOne(rate);
	}

	/** The stored switch over the environment default, both under the extended module. */
	private boolean billingEnabled() {
		ServerSettings.TimeTracking stored = settings.get().getTimeTracking();
		HinataProperties.TimeTracking env = properties.getTimeTracking();
		boolean advanced = stored != null && stored.getAdvancedEnabled() != null ? stored.getAdvancedEnabled()
				: env.isAdvancedEnabled();
		boolean billing = stored != null && stored.getBillingEnabled() != null ? stored.getBillingEnabled()
				: env.isBillingEnabled();
		return advanced && billing;
	}

	private String currency() {
		ServerSettings.TimeTracking stored = settings.get().getTimeTracking();
		return stored != null && stored.getCurrency() != null ? stored.getCurrency()
				: properties.getTimeTracking().getCurrency();
	}

	/** One person's grant for a year, and the accrual that follows from it. */
	private void grantDemoYear(User person, Object typeId, int year, int allowance, int accrued,
			User admin, java.util.Date now) {
		mongo.getCollection("time_off_entitlements").insertOne(new org.bson.Document()
				.append("userId", person.getId())
				.append("typeId", String.valueOf(typeId))
				.append("year", year)
				.append("allowanceMilliDays", allowance)
				.append("accruedMilliDays", accrued)
				.append("source", "TYPE_DEFAULT")
				.append("grantedBy", admin.getId())
				.append("grantedAt", now));
		mongo.getCollection("time_off_ledger").insertOne(new org.bson.Document()
				.append("userId", person.getId())
				.append("typeId", String.valueOf(typeId))
				.append("year", year)
				.append("kind", "ACCRUAL")
				.append("milliDays", accrued)
				.append("effectiveOn", utcDay(LocalDate.of(year, 1, 1)))
				.append("actorId", admin.getId())
				.append("createdAt", now));
	}

	/** A day kept by hand, unless the calendar has that day already. */
	private void holiday(org.bson.types.ObjectId calendarId, LocalDate date, String name, boolean halfDay,
			java.util.Date now) {
		org.bson.Document document = new org.bson.Document()
				.append("name", name)
				.append("source", "MANUAL")
				.append("createdAt", now);
		if (halfDay) {
			document.append("halfDay", true);
		}
		mongo.getCollection("holidays").updateOne(
				new org.bson.Document("calendarId", calendarId.toHexString()).append("date", utcDay(date)),
				new org.bson.Document("$setOnInsert", document),
				new com.mongodb.client.model.UpdateOptions().upsert(true));
	}

	private static java.util.Date utcDay(LocalDate day) {
		return java.util.Date.from(day.atStartOfDay().toInstant(ZoneOffset.UTC));
	}

	/**
	 * One entry that knows when it happened: the shape a stopped timer leaves.
	 *
	 * <p>{@code daysAgo} rather than a fixed date, so the demo workspace reads as
	 * "yesterday" whenever it is seeded. The hour is UTC, like every other date
	 * this class writes: the seeder has no user to read a zone from, and a demo
	 * instance more than a few hours off UTC will read its afternoon at an odd
	 * time of day — which is the same trade the {@code track} rows above make.
	 */
	private void timed(User user, Project p, String title, String description, String activity,
			int daysAgo, int hour, int minute, int minutes, List<String> tags) {
		Issue issue = findIssue(p, title);
		if (issue == null) {
			return;
		}
		saveTimed(user, p.getId(), issue.getId(), description, activity, daysAgo, hour, minute,
				minutes, WorkItem.Source.TIMER, tags);
	}

	/** An entry belonging to no project — visible to its owner and to admins, nobody else. */
	private void unfiled(User user, String description, String activity, int daysAgo, int hour,
			int minute, int minutes, List<String> tags) {
		saveTimed(user, null, null, description, activity, daysAgo, hour, minute, minutes,
				WorkItem.Source.APP, tags);
	}

	/**
	 * The catalogue behind the words the entries above carry.
	 *
	 * <p>Written as documents rather than through the module's own repository,
	 * and that is the point: {@code time_tags} is a stored shape, and the seeder
	 * naming the module's classes to fill it would be the first step towards it
	 * calling the module's service — which is exactly what the boundary rule in
	 * {@code ModuleBoundaryTest} exists to catch. Three rows, so the picker and
	 * the admin list have something honest in a screenshot.
	 *
	 * <p>{@code normalized} carries the unique index: two names differing only in
	 * case are one tag, and the seeder has to spell that the same way the module
	 * does.
	 */
	private void timeTags() {
		if (mongo.getCollection("time_tags").countDocuments() > 0) {
			return;
		}
		int hue = 0;
		for (String name : List.of("Pairing", "Review", "Meeting")) {
			mongo.getCollection("time_tags").insertOne(new org.bson.Document()
					.append("name", name)
					.append("normalized", name.toLowerCase(java.util.Locale.ROOT))
					.append("hue", Project.labelHueAt(hue++))
					.append("createdAt", java.util.Date.from(Instant.now())));
		}
	}

	/**
	 * Three timesheet submissions: two waiting, one signed off.
	 *
	 * <p>All of them cover <em>past</em> months, and that is the whole design of
	 * this method rather than an accident of the dates. A submitted period is
	 * immutable — that is what submitting means — so seeding one over the week the
	 * rest of the demo data lives in would hand every screenshot a read-only
	 * timesheet and a calendar that refuses to be typed into. Past months hold no
	 * seeded entries, so the rows show what the inbox and the status chips look
	 * like while the current period stays open and demonstrable.
	 *
	 * <p>{@code totalMinutes} is a plausible figure rather than a sum of entries,
	 * for the same reason: there are no entries in those months to add up. It is a
	 * snapshot field on the document and is never what a report counts.
	 *
	 * <p>Written as raw documents, like {@link #timeTags()} and for the same
	 * reason: these belong to the extended module, and the seeder is not allowed to
	 * reach into it (see {@code ModuleBoundaryTest}).
	 */
	private void timesheetApprovals(Project hin, Project mob, User admin, User lena) {
		if (mongo.getCollection("timesheet_approvals").countDocuments() > 0) {
			return;
		}
		LocalDate lastMonth = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).minusMonths(1);
		LocalDate monthBefore = lastMonth.minusMonths(1);
		approval(lena, hin, lastMonth, "SUBMITTED", 7_320, null, null);
		approval(lena, mob, lastMonth, "SUBMITTED", 1_980, null, null);
		approval(admin, hin, monthBefore, "APPROVED", 8_160, lena.getId(),
				"Matches the sprint report.");
	}

	/** One timesheet submission for a whole calendar month. */
	private void approval(User user, Project project, LocalDate monthStart, String status,
			int minutes, String decidedBy, String note) {
		LocalDate monthEnd = monthStart.withDayOfMonth(monthStart.lengthOfMonth());
		Instant submittedAt = monthEnd.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
		org.bson.Document event = new org.bson.Document()
				.append("at", java.util.Date.from(submittedAt))
				.append("by", user.getId())
				.append("to", "SUBMITTED");
		List<org.bson.Document> history = new ArrayList<>(List.of(event));
		org.bson.Document document = new org.bson.Document()
				// The optimistic lock, written by hand because this is a raw document.
				// Without it Spring Data reads the row back with a null version, decides
				// it is a *new* entity, and the first decision on it answers 500 with a
				// duplicate-key error on its own id.
				.append("version", 0L)
				.append("userId", user.getId())
				.append("projectId", project.getId())
				.append("periodStart", java.util.Date.from(
						monthStart.atStartOfDay().toInstant(ZoneOffset.UTC)))
				.append("periodEnd", java.util.Date.from(
						monthEnd.atStartOfDay().toInstant(ZoneOffset.UTC)))
				.append("periodType", "MONTHLY")
				.append("status", status)
				.append("totalMinutes", minutes)
				.append("submittedAt", java.util.Date.from(submittedAt))
				.append("createdAt", java.util.Date.from(submittedAt));
		if (decidedBy != null) {
			Instant decidedAt = submittedAt.plus(Duration.ofHours(20));
			document.append("decidedBy", decidedBy)
					.append("decidedAt", java.util.Date.from(decidedAt))
					.append("note", note);
			history.add(new org.bson.Document()
					.append("at", java.util.Date.from(decidedAt))
					.append("by", decidedBy)
					.append("from", "SUBMITTED")
					.append("to", status)
					.append("note", note));
		}
		mongo.getCollection("timesheet_approvals").insertOne(document.append("history", history));
	}

	private void saveTimed(User user, String projectId, String issueId, String description,
			String activity, int daysAgo, int hour, int minute, int minutes,
			WorkItem.Source source, List<String> tags) {
		saveTimed(user, projectId, issueId, description, activity,
				LocalDate.now(ZoneOffset.UTC).minusDays(daysAgo), hour, minute, minutes, source, tags, false);
	}

	private WorkItem saveTimed(User user, String projectId, String issueId, String description,
			String activity, LocalDate day, int hour, int minute, int minutes,
			WorkItem.Source source, List<String> tags, boolean billable) {
		Instant start = day.atTime(hour, minute).toInstant(ZoneOffset.UTC);
		return workItems.save(WorkItem.builder()
				.issueId(issueId)
				.projectId(projectId)
				.userId(user.getId())
				.date(day)
				.durationMinutes(minutes)
				.activityType(activity)
				.description(description)
				.startedAt(start)
				.endedAt(start.plus(Duration.ofMinutes(minutes)))
				.tags(new ArrayList<>(tags))
				.source(source)
				.billable(billable)
				.build());
	}

	/**
	 * One person's week on one issue: a work item per weekday that carries
	 * minutes. The weekend is not passed at all rather than passed as zeros —
	 * five numbers is the shape of the timesheet's working week.
	 *
	 * <p>Days after today are skipped. A seed run is not a Friday run: seeded on
	 * a Tuesday, writing all five would book Wednesday to Friday as work already
	 * done, and {@link #syncSpent()} would then report that future work as time
	 * spent on the issue. What a mid-week workspace shows instead is the week so
	 * far, which is what a timesheet looks like on a Tuesday anyway.
	 */
	private void track(User user, Project p, String title, String activity, LocalDate monday,
			int... minutesMonToFri) {
		Issue issue = findIssue(p, title);
		if (issue == null) {
			return;
		}
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		for (int day = 0; day < minutesMonToFri.length; day++) {
			if (minutesMonToFri[day] == 0 || monday.plusDays(day).isAfter(today)) {
				continue;
			}
			workItems.save(WorkItem.builder()
					.issueId(issue.getId())
					.projectId(p.getId())
					.userId(user.getId())
					.date(monday.plusDays(day))
					.durationMinutes(minutesMonToFri[day])
					.activityType(activity)
					.description("Demo tracked work")
					.source(WorkItem.Source.APP)
					.billable(false)
					.build());
		}
	}

	/**
	 * Brings each issue's spent time up to what its work items add up to — what
	 * {@code TimeTrackingService} does on every logged item, which the seeder
	 * bypasses by writing to the repository directly. The issue panel prints
	 * "spent of estimate" immediately above the list of those work items, so a
	 * header claiming less than the rows under it is the first thing a screenshot
	 * shows.
	 *
	 * <p>Never lowers a value: the seeded spent time stands for work done before
	 * this week, for which there are no work items to find.
	 */
	private void syncSpent() {
		Map<String, Integer> trackedPerIssue = new LinkedHashMap<>();
		for (WorkItem item : workItems.findAll()) {
			trackedPerIssue.merge(item.getIssueId(), item.getDurationMinutes(), Integer::sum);
		}
		trackedPerIssue.forEach((issueId, tracked) -> mongo.updateFirst(
				Query.query(Criteria.where("_id").is(issueId).and("spentMinutes").lt(tracked)),
				new Update().set("spentMinutes", tracked), Issue.class));
	}

	/**
	 * The seeded issue with this title in this project — how both the watchers
	 * and the work items above name their issues. Titles rather than readable
	 * ids: the ids fall out of the seeding order, so inserting one issue above
	 * would silently move every subscription and every logged hour one row down.
	 */
	private Issue findIssue(Project p, String title) {
		Issue issue = mongo.findOne(Query.query(Criteria.where("projectId").is(p.getId())
				.and("title").is(title)), Issue.class);
		if (issue == null) {
			log.warn("[demo] no issue titled \"{}\" in {} — renamed?", title, p.getKey());
		}
		return issue;
	}

	// ---- knowledge base ----------------------------------------------------

	/**
	 * Seeds a small, organisation-wide knowledge base whose markdown bodies
	 * cross-link to the *real* seeded issues ({@code {{issue:HIN-n}}}), people
	 * ({@code {{user:<id>}}}) and other articles ({@code {{doc:<id>}}}). Mirrors
	 * the spaces/articles the frontend KB renders — but as genuine backend data.
	 */
	private void seedKnowledge(Team core, Team dsgn, Project hin, Project inf,
			User admin, User tomas, User lena, User amara, User mei, User jonas) {
		String u = "{{user:" + admin.getId() + "}}";

		// --- spaces (persisted; carry their own icon/hue/description) ----------
		space("Engineering", "code-xml", 250, 0, admin,
				"Architecture, services, release & on-call runbooks.");
		space("Product", "compass", 155, 1, admin,
				"Specs, workflow rules and decision records.");
		space("Design", "palette", 300, 2, admin,
				"Brand, motion and the Hive design system.");
		space("Operations", "server-cog", 200, 3, admin,
				"Infra, deploy and observability.");

		// --- Engineering — team-wide (CORE team) ---------------------------
		Article engHome = teamArticle(core, "Engineering", "code-xml", "Engineering handbook", null,
				admin, List.of("handbook"), 0,
				"# Engineering handbook\n\nHow we build, ship and run Hinata. Start with the "
						+ "**Release checklist** before any deploy.\n\n:::info\nEvery production change "
						+ "goes through review, CI and a tagged release.\n:::\n\nMaintained by " + u + ".");
		Article release = teamArticle(core, "Engineering", "rocket", "Release checklist & version gating",
				engHome.getId(), jonas, List.of("release", "ci"), 0,
				"## Release checklist\n\nBefore cutting a release:\n\n- [ ] All blocking issues closed\n"
						+ "- [ ] CI green on `main`\n- [ ] Version bumped & tagged\n\nThe self-host deploy "
						+ "is automated in {{issue:HIN-5}}. Owner: {{user:" + jonas.getId() + "}}.\n\n"
						+ "### Version gating\n\nThe `/meta` endpoint advertises the minimum client "
						+ "version; older apps show an upgrade gate.");
		teamArticle(core, "Engineering", "key-round", "Auth & token refresh", engHome.getId(),
				tomas, List.of("auth", "api"), 1,
				"## Auth & token refresh\n\nAccess + refresh tokens, rotated on use.\n\n:::warn\nWhen two "
						+ "requests refresh at once, the second can present a used refresh token. Tracked in "
						+ "{{issue:HIN-3}} — owner {{user:" + tomas.getId() + "}}.\n:::\n\n```ts\nlet inflight: "
						+ "Promise<Tokens> | null = null;\nasync function refresh() { /* dedupe */ }\n```\n\n"
						+ "See also the release flow in {{doc:" + release.getId() + "}}.");

		// --- Product — project-scoped (HIN project) ------------------------
		Article prodHome = projectArticle(hin, "Product", "compass", "Product principles", null, lena,
				List.of("product"), 0,
				"# Product principles\n\nCalm, fast, keyboard-first. We bias toward fewer, sharper "
						+ "surfaces over many shallow ones.\n\nRoadmap themes live with the board redesign "
						+ "{{issue:HIN-1}}.");
		projectArticle(hin, "Product", "sparkles", "Board views v2 spec", prodHome.getId(), lena,
				List.of("board", "spec"), 0,
				"## Board views v2\n\nBoard · Backlog · Timeline, with a people filter and a calmer "
						+ "column rhythm.\n\nDriven by {{issue:HIN-1}}; the drag performance work is "
						+ "{{issue:HIN-2}} ({{user:" + amara.getId() + "}}).\n\n| View | Groups by |\n"
						+ "| --- | --- |\n| Board | State |\n| Backlog | Sprint |\n| Timeline | Dates |");

		// --- Design — team-wide (DSGN team) --------------------------------
		teamArticle(dsgn, "Design", "palette", "The Hive design system", null, lena,
				List.of("design", "tokens"), 0,
				"# The Hive design system\n\nNavy rail, warm-paper canvas, honey-amber accents.\n\n"
						+ "Inline editing on the issue detail is {{issue:HIN-3}}. Reviewed by " + u + ".");

		// --- Operations — project-scoped (INF project) ---------------------
		Article ops = projectArticle(inf, "Operations", "server-cog", "Self-hosting guide", null, jonas,
				List.of("infra", "deploy"), 0,
				"# Self-hosting guide\n\nReverse proxy, TLS, MongoDB and the bundled app.\n\n"
						+ "Blue-green deploys are scripted in {{issue:HIN-5}}.");
		projectArticle(inf, "Operations", "database-backup", "Backups & restore", ops.getId(), jonas,
				List.of("infra", "backup"), 0,
				"## Backups & restore\n\nNightly `mongodump`, encrypted off-site. Test the restore "
						+ "monthly.\n\nOn-call: {{user:" + mei.getId() + "}}.");
	}

	private Space space(String name, String icon, int hue, int sortOrder, User author, String desc) {
		return spaceRepo.save(Space.builder()
				.name(name)
				.icon(icon)
				.hue(hue)
				.description(desc)
				.sortOrder(sortOrder)
				.authorId(author.getId())
				.build());
	}

	private Article teamArticle(Team team, String space, String icon, String title, String parentId,
			User author, List<String> tags, int sortOrder, String body) {
		return article(null, team.getId(), space, icon, title, parentId, author, tags, sortOrder, body);
	}

	private Article projectArticle(Project project, String space, String icon, String title,
			String parentId, User author, List<String> tags, int sortOrder, String body) {
		return article(project.getId(), null, space, icon, title, parentId, author, tags, sortOrder,
				body);
	}

	private Article article(String projectId, String teamId, String space, String icon, String title,
			String parentId, User author, List<String> tags, int sortOrder, String body) {
		// The seeder authors the dialect (callouts, {{issue:…}} links) as markdown
		// because it reads far better in Java than a node tree would; the same
		// converter every other markdown source uses turns it into a document.
		RichText seeded = richText.fromMarkdown(body);
		return articleRepo.save(Article.builder()
				.projectId(projectId)
				.teamId(teamId)
				.parentId(parentId)
				.space(space)
				.icon(icon)
				.title(title)
				.content(seeded.text())
				.contentDoc(seeded.doc())
				.referencedIssueKeys(new ArrayList<>(seeded.issueKeys()))
				.tags(new ArrayList<>(tags))
				.authorId(author.getId())
				.sortOrder(sortOrder)
				.build());
	}

	/**
	 * Two events with shifts in every state the plan shows (HIN-43), only where shift planning is
	 * on: a company's trade-fair stand over five days in HIN, and a club's summer party with five
	 * shifts in MOB. Between them there are shifts still short of people, shifts at their need,
	 * shifts over their need below the upper limit and shifts at the upper limit. The admin holds
	 * two places, both at the party.
	 *
	 * <p>Raw documents, like the other modules': the seeder may name the module's stored entities
	 * and nothing else, and writing collections by name does not even need that. Every counter is
	 * the number of places written beside it.
	 */
	private void shifts(Project hin, Project mob, User admin) {
		if (!flags.enabled("shift_planning") || mongo.getCollection("shift_events").countDocuments() > 0) {
			return;
		}
		java.time.ZoneId berlin = java.time.ZoneId.of("Europe/Berlin");
		Map<String, User> people = new LinkedHashMap<>();
		for (String name : List.of("tomas", "lena", "amara", "mei", "jonas")) {
			users.findByUsernameIgnoreCase(name).ifPresent(user -> people.put(name, user));
		}
		people.put("admin", admin);

		LocalDate fairMonday = LocalDate.now(berlin).with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.MONDAY));
		String fair = shiftEvent(hin, admin, "Trade fair stand", "Hall 4, stand B12",
				"Our stand at the regional trade fair. Two people per slot answer questions and show the product.",
				at(fairMonday, 8, 0, berlin), at(fairMonday.plusDays(4), 19, 0, berlin));
		// Mornings need two and take three, afternoons need two and have no upper limit.
		String[][] mornings = { { "tomas", "jonas" }, { "mei", "amara", "tomas" }, { "tomas", "lena" },
				{ "tomas" }, { "tomas" } };
		String[][] afternoons = { { "lena" }, { "jonas" }, { "amara", "mei", "jonas" }, {}, {} };
		for (int day = 0; day < 5; day++) {
			LocalDate date = fairMonday.plusDays(day);
			demoShift(hin, fair, "Stand duty, morning", at(date, 8, 30, berlin), at(date, 13, 30, berlin), 2, 3,
					admin, people, mornings[day]);
			demoShift(hin, fair, "Stand duty, afternoon", at(date, 13, 30, berlin), at(date, 18, 30, berlin), 2,
					null, admin, people, afternoons[day]);
		}

		LocalDate partyDay = fairMonday.plusDays(12);
		String party = shiftEvent(mob, admin, "Summer party of the sports club", "Clubhouse garden",
				"Members and families celebrate the season. Helpers set up, run the stalls and clear away.",
				at(partyDay, 10, 0, berlin), at(partyDay, 22, 0, berlin));
		demoShift(mob, party, "Setting up", at(partyDay, 10, 0, berlin), at(partyDay, 13, 0, berlin), 3, null,
				admin, people, "admin", "amara");
		demoShift(mob, party, "Grill", at(partyDay, 13, 0, berlin), at(partyDay, 17, 0, berlin), 2, 2,
				admin, people, "lena", "mei");
		demoShift(mob, party, "Cake buffet", at(partyDay, 13, 0, berlin), at(partyDay, 17, 0, berlin), 1, 3,
				admin, people, "admin", "amara");
		demoShift(mob, party, "Children's games", at(partyDay, 14, 0, berlin), at(partyDay, 17, 0, berlin), 2, null,
				admin, people);
		demoShift(mob, party, "Clearing away", at(partyDay, 19, 0, berlin), at(partyDay, 22, 0, berlin), 3, 5,
				admin, people, "lena", "mei", "amara");
	}

	private static java.util.Date at(LocalDate day, int hour, int minute, java.time.ZoneId zone) {
		return java.util.Date.from(day.atTime(hour, minute).atZone(zone).toInstant());
	}

	private String shiftEvent(Project project, User admin, String title, String location, String description,
			java.util.Date start, java.util.Date end) {
		org.bson.types.ObjectId id = new org.bson.types.ObjectId();
		java.util.Date now = new java.util.Date();
		mongo.getCollection("shift_events").insertOne(new org.bson.Document("_id", id)
				.append("projectId", project.getId()).append("title", title).append("description", description)
				.append("location", location).append("startsAt", start).append("endsAt", end)
				.append("timezone", "Europe/Berlin").append("cancelled", false).append("selfAssignable", true)
				.append("createdBy", admin.getId()).append("createdAt", now).append("updatedAt", now));
		return id.toHexString();
	}

	/** One shift and its places; the first person on a shift confirmed, the rest assigned by the admin. */
	private void demoShift(Project project, String eventId, String title, java.util.Date start, java.util.Date end,
			int required, Integer max, User admin, Map<String, User> people, String... names) {
		org.bson.types.ObjectId id = new org.bson.types.ObjectId();
		java.util.Date now = new java.util.Date();
		List<User> on = java.util.Arrays.stream(names).map(people::get).filter(java.util.Objects::nonNull).toList();
		org.bson.Document shift = new org.bson.Document("_id", id).append("eventId", eventId)
				.append("projectId", project.getId()).append("title", title).append("startsAt", start)
				.append("endsAt", end).append("requiredHelpers", required).append("assignedCount", on.size())
				.append("cancelled", false).append("deleted", false).append("createdAt", now).append("updatedAt", now);
		if (max != null) {
			shift.append("maxHelpers", max);
		}
		mongo.getCollection("shifts").insertOne(shift);
		for (int i = 0; i < on.size(); i++) {
			User person = on.get(i);
			boolean self = i == 0;
			org.bson.Document assignment = new org.bson.Document("_id", new org.bson.types.ObjectId())
					.append("shiftId", id.toHexString()).append("eventId", eventId)
					.append("projectId", project.getId()).append("userId", person.getId())
					.append("startsAt", start).append("endsAt", end).append("cancelled", false)
					.append("status", self ? "CONFIRMED" : "ASSIGNED").append("createdAt", now);
			if (!self) {
				assignment.append("assignedBy", admin.getId());
			}
			mongo.getCollection("shift_assignments").insertOne(assignment);
		}
	}
}
