package com.ahmadre.hinata.project;

import com.ahmadre.openfle.mongodb.EncryptedField;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.index.TextIndexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Data
@Builder
@Document("projects")
// visibleTo(user) filters projects by membership + non-archived on every issue
// open (and every list); these serve those queries as IXSCANs instead of
// COLLSCANs over the whole projects collection.
@CompoundIndex(name = "member_archived", def = "{'memberIds': 1, 'archived': 1}")
@CompoundIndex(name = "archived_idx", def = "{'archived': 1}")
// "Which projects does this person lead?" (the team calendar's own groups and its band,
// HIN-118): without these an $or over memberIds, leadIds and leadId scanned every project.
@CompoundIndex(name = "lead_ids", def = "{'leadIds': 1}")
@CompoundIndex(name = "lead_id", def = "{'leadId': 1}", sparse = true)
public class Project {

	/** The most labels a project's vocabulary holds. */
	public static final int MAX_LABELS = 1_000;

	@Id
	private String id;

	/** Short uppercase key used for issue numbering, e.g. "ASTA" -> ASTA-42. */
	@Indexed(unique = true)
	private String key;

	@TextIndexed(weight = 10)
	private String name;

	@TextIndexed(weight = 2)
	private String description;

	/** User id of the primary project lead; mirrors {@code leadIds.get(0)}. */
	private String leadId;

	/** Project leads (>= 1). The first entry is the primary lead. */
	@Builder.Default
	private List<String> leadIds = new ArrayList<>();

	@Builder.Default
	private List<String> memberIds = new ArrayList<>();

	/** Ordered workflow states (>= 2); doubles as default agile board columns.
	 * The state {@code name} is the canonical key issues reference; the stable
	 * {@code id} is used to detect renames and as a UI list key. */
	@Builder.Default
	private List<WorkflowState> workflowStates = defaultWorkflow();

	/** States counted as "done", by state <em>name</em> (>= 1). Kept as names so
	 * issue/dashboard/report queries can match {@code Issue.state} directly. */
	@Builder.Default
	private List<String> resolvedStates = new ArrayList<>(DEFAULT_RESOLVED);

	/** Reusable, colored issue labels ("Stichworte"). Grows automatically as
	 * issues are tagged; the assignable vocabulary surfaced by the app. */
	@Builder.Default
	private List<Label> labels = new ArrayList<>();

	/** Accent color (hex) used by the app, following the pastel design system. */
	@Builder.Default
	private String color = "#AEC6F4";

	/**
	 * Relative, cache-busted URL of the uploaded project avatar (null = draw the
	 * key on the {@link #color} accent, as before). Written only by
	 * {@link ProjectAvatarService}: it is an address the app renders, never a
	 * value a client may hand in, so it is deliberately absent from
	 * {@link ProjectUpdateRequest}.
	 */
	private String avatarUrl;

	@Builder.Default
	private boolean archived = false;

	/**
	 * The one date the project's relative deadlines are counted from — the day of the event, the
	 * action day, the party. Null while nobody has set one, which is the normal state of a
	 * template: its issues carry offsets and no dates at all until a project is made from it.
	 *
	 * <p>One date per project rather than an offset to some milestone issue, because that is the
	 * case the feature was asked for and anything else would be a dependency calculation nobody
	 * requested. Only read while {@code project_templates} is on; a stored value on an instance
	 * that switched the module off is kept and simply not acted on.
	 */
	private LocalDate eventDate;

	/**
	 * Which holiday calendar a working-day offset skips, or null for weekends alone.
	 *
	 * <p>A calendar, never a person: the question is "is this a working day here", not "is
	 * anybody available". A deadline must not move because somebody booked leave.
	 */
	private String workdayCalendarId;

	/**
	 * Whether this project is offered as a template rather than listed among the running ones.
	 *
	 * <p>A marker, not a second kind of object: same rights, same search, same boards. The only
	 * difference is where it appears and that it offers "create a project from this", which is
	 * exactly why there is no parallel world of permissions to maintain.
	 *
	 * <p>Stored as a wrapper because every project written before this field existed lacks it,
	 * and Spring Data's constructor mapping rejects a null for a primitive. The accessors below
	 * keep the boolean API.
	 */
	@Builder.Default
	@Getter(AccessLevel.NONE)
	@Setter(AccessLevel.NONE)
	private Boolean template = false;

	@JsonProperty("template")
	public boolean isTemplate() {
		return Boolean.TRUE.equals(template);
	}

	public void setTemplate(boolean template) {
		this.template = template;
	}

	/**
	 * How a new relative deadline on this project counts — calendar or working days — or
	 * null to follow the organisation's default. A default for what the deadline editor
	 * preselects, never a rule: each deadline keeps the basis it was saved with, so
	 * changing this moves no date.
	 */
	private com.ahmadre.hinata.common.RelativeDate.Basis deadlineBasis;

	/** Monotonic counter backing per-project issue numbers. */
	@Builder.Default
	private long issueCounter = 0;

	/**
	 * Per-project Git repository connection + development automation. {@code null}
	 * until a repository is linked in project settings. Git integration is strictly
	 * per project: each project owns its provider + repo and its own automation
	 * rules, expressed against <em>this</em> project's {@link WorkflowState} ids.
	 * See {@code com.ahmadre.hinata.git}.
	 */
	private Git git;

	/**
	 * Additional connected repositories beyond the primary {@link #git}. A project
	 * can track work across several repos (e.g. an app + a server). Each entry is a
	 * full connection with its own identity, token and webhook, but automation
	 * rules + branch template are shared and read from the primary {@code git}.
	 */
	@Builder.Default
	private List<Git> extraRepos = new ArrayList<>();

	/** Every connected repository, primary first (empty when none is linked). */
	@JsonIgnore
	public List<Git> allRepos() {
		List<Git> all = new ArrayList<>();
		if (git != null) all.add(git);
		if (extraRepos != null) all.addAll(extraRepos);
		return all;
	}

	@CreatedDate
	private Instant createdAt;

	@LastModifiedDate
	private Instant updatedAt;

	/**
	 * What somebody an issue of this project is shared with may know of the project: enough to
	 * render the issue (name, key, colour, states, labels), none of its people, repositories or
	 * settings. Empty lists rather than nulls, so a client that iterates them keeps working.
	 */
	public Project publicView() {
		return Project.builder()
				.id(id)
				.key(key)
				.name(name)
				.color(color)
				.avatarUrl(avatarUrl)
				.archived(archived)
				.workflowStates(workflowStates == null ? new ArrayList<>() : new ArrayList<>(workflowStates))
				.resolvedStates(resolvedStates == null ? new ArrayList<>() : new ArrayList<>(resolvedStates))
				.labels(labels == null ? new ArrayList<>() : new ArrayList<>(labels))
				.leadIds(new ArrayList<>())
				.memberIds(new ArrayList<>())
				.extraRepos(new ArrayList<>())
				.build();
	}

	/** Ordered workflow state names — what issues/boards key off of. */
	public List<String> workflowStateNames() {
		List<String> names = new ArrayList<>();
		if (workflowStates != null) {
			for (WorkflowState s : workflowStates) names.add(s.getName());
		}
		return names;
	}

	/** Reusable label names. */
	public List<String> labelNames() {
		List<String> names = new ArrayList<>();
		if (labels != null) {
			for (Label l : labels) names.add(l.getName());
		}
		return names;
	}

	@Data
	@Builder
	@NoArgsConstructor
	@AllArgsConstructor
	public static class Label {
		private String id;
		private String name;
		private int hue;
	}

	@Data
	@Builder
	@NoArgsConstructor
	@AllArgsConstructor
	public static class WorkflowState {
		private String id;
		private String name;
		private int hue;
	}

	/**
	 * Per-project Git repository connection. The client only ever sees repo
	 * identity + sync metadata + automation; the provider access token is stored
	 * encrypted and {@link JsonIgnore}'d so it is never serialized to a client.
	 */
	@Data
	@Builder
	@NoArgsConstructor
	@AllArgsConstructor
	public static class Git {
		/** Stable per-connection id, so a specific repo can be re-synced / removed. */
		private String id;
		/** Provider id: {@code github} | {@code gitlab} | {@code bitbucket}. */
		private String provider;
		/**
		 * Host of a self-hosted server ({@code git.example.org[:port]}) whose API this
		 * connection talks to; null for the provider's public service. Only hosts an
		 * operator approved in {@code HINATA_GIT_SELF_HOSTED_HOSTS} are ever stored.
		 */
		private String apiHost;
		/** Org / group / workspace slug that owns the repository. */
		private String owner;
		/** Repository / project name. */
		private String repo;
		@Builder.Default
		private String defaultBranch = "main";
		/** User id that linked the repository. */
		private String connectedBy;
		private Instant connectedAt;
		private Instant lastSyncAt;
		/** How the repo was linked: {@code oauth} | {@code token}. */
		private String method;
		/** Suggested branch name; {@code {key}} / {@code {summary}} are filled per issue. */
		@Builder.Default
		private String branchTemplate = "{key}-{summary}";
		@Builder.Default
		private Automation automation = Automation.off();
		/** Provider access token, encrypted at rest by OpenFLE. Never sent to clients. */
		@JsonIgnore
		@Field("encryptedToken")
		@EncryptedField("git.token")
		private String token;
		/** Provider webhook id, kept so the hook can be removed on disconnect. Never sent to clients. */
		@JsonIgnore
		private String webhookId;
		/** Webhook signing secret, encrypted at rest by OpenFLE. Never sent to clients. */
		@JsonIgnore
		@Field("encryptedWebhookSecret")
		@EncryptedField("git.webhookSecret")
		private String webhookSecret;
	}

	/**
	 * Repo-event → workflow-transition rules, per project. Each rule stores a
	 * {@link WorkflowState#getId() state id} (never a name) so renaming/reordering
	 * the workflow never breaks a rule and a rule can never point at a state that
	 * no longer exists. All rules default to {@code off}.
	 */
	@Data
	@Builder
	@NoArgsConstructor
	@AllArgsConstructor
	public static class Automation {
		@Builder.Default
		private Rule branchCreated = Rule.off();
		@Builder.Default
		private Rule commitPushed = Rule.off();
		@Builder.Default
		private Rule prOpened = Rule.off();
		@Builder.Default
		private Rule prMerged = Rule.off();
		/** Parse {@code #comment} / {@code #time} / transitions in commit messages. */
		@Builder.Default
		private boolean smartCommits = true;

		/** All rules off, smart commits on — the state right after connecting. */
		public static Automation off() {
			return Automation.builder().build();
		}
	}

	@Data
	@Builder
	@NoArgsConstructor
	@AllArgsConstructor
	public static class Rule {
		private boolean on;
		/** Target {@link WorkflowState#getId()} in this project's workflow. */
		private String toStateId;

		public static Rule off() {
			return Rule.builder().on(false).build();
		}
	}

	/** Generates a short stable id for a workflow state / label. */
	public static String newId() {
		return UUID.randomUUID().toString().substring(0, 8);
	}

	// Default workflow per the product spec (names + oklch hues).
	private static final List<String> DEFAULT_STATE_NAMES =
			List.of("Open", "In Progress", "In Parking", "In Review", "Done");
	private static final List<Integer> DEFAULT_STATE_HUES = List.of(250, 70, 255, 300, 155);
	public static final List<String> DEFAULT_RESOLVED = List.of("Done");

	/** A fresh default workflow (new ids each call). */
	public static List<WorkflowState> defaultWorkflow() {
		List<WorkflowState> states = new ArrayList<>();
		for (int i = 0; i < DEFAULT_STATE_NAMES.size(); i++) {
			states.add(WorkflowState.builder()
					.id(newId())
					.name(DEFAULT_STATE_NAMES.get(i))
					.hue(DEFAULT_STATE_HUES.get(i))
					.build());
		}
		return states;
	}

	/** Default hue for a state by its (case-insensitive) name; used by the boot
	 * migration when upgrading legacy string-only workflow arrays. */
	public static int defaultHueForState(String name) {
		if (name != null) {
			if ("Backlog".equalsIgnoreCase(name.trim())) {
				return 255; // legacy default state (pre "In Parking" workflow)
			}
			for (int i = 0; i < DEFAULT_STATE_NAMES.size(); i++) {
				if (DEFAULT_STATE_NAMES.get(i).equalsIgnoreCase(name.trim())) {
					return DEFAULT_STATE_HUES.get(i);
				}
			}
		}
		return 250; // neutral indigo fallback
	}

	/** Distinct, evenly-spread label hues (matches the Flutter/HTML palette). */
	public static final List<Integer> LABEL_HUES = List.of(70, 250, 300, 200, 155, 20, 330, 45);

	public static int labelHueAt(int index) {
		return LABEL_HUES.get(Math.floorMod(index, LABEL_HUES.size()));
	}
}
