package com.ahmadre.hinata.issue;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.board.AgileBoard;
import com.ahmadre.hinata.board.AgileBoardRepository;
import com.ahmadre.hinata.board.Sprint;
import com.ahmadre.hinata.content.ContentKind;
import com.ahmadre.hinata.content.ContentOrigin;
import com.ahmadre.hinata.content.ContentRef;
import com.ahmadre.hinata.content.MarkState;
import com.ahmadre.hinata.board.SprintRepository;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.notification.IssueChangeDiff;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.richtext.RichText;
import com.ahmadre.hinata.richtext.TextCheck;
import com.ahmadre.hinata.richtext.TextField;
import com.ahmadre.hinata.richtext.TextVerdict;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectService;
import com.ahmadre.hinata.storage.StorageService;
import com.ahmadre.hinata.storage.UploadCandidate;
import com.ahmadre.hinata.storage.UploadKind;
import com.ahmadre.hinata.timetracking.WorkItem;
import com.ahmadre.hinata.timetracking.WorkItemRepository;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserController;
import com.ahmadre.hinata.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;
import org.springframework.data.mongodb.core.aggregation.AggregationOptions;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class IssueService {

	// Distinct name: several methods use a local `log` list, so we can't rely on
	// Lombok's @Slf4j `log` field here.
	private static final Logger LOGGER = LoggerFactory.getLogger(IssueService.class);

	private final IssueRepository issues;
	private final IssueCommentRepository comments;
	private final IssueActivityRepository activities;
	private final IssueLinkRepository links;
	private final IssueLinkEvents linkEvents;
	private final CommentEvents commentEvents;
	private final ProjectService projects;
	private final NotificationService notifications;
	private final StorageService storage;
	private final WorkItemRepository workItems;
	private final AuditService audit;
	private final MongoTemplate mongo;
	// Read-only repos used only by the aggregate detail() bootstrap below (sprint
	// picker + minimal referenced-user directory), collapsing the client's
	// issue-open fan-out into one round-trip.
	private final AgileBoardRepository boardRepo;
	private final SprintRepository sprintRepo;
	private final UserRepository userRepo;

	/**
	 * What a relative deadline resolves to, answered by the module that owns offsets
	 * ({@code template}). Asked after every write so the stored {@code dueDate} is always the
	 * offset's result, and a no-op for the issues that carry none — which is nearly all of them.
	 */
	private final IssueDeadlinePolicy deadlines;

	/** Who may see an issue: its project's people and those it is shared with. */
	private final IssueReach reach;

	/** What deleting takes along: stored objects and the copies of the words (HIN-169). */
	private final DeletedContent deleted;

	/** Titles, descriptions and comments are checked before they are stored (HIN-176). */
	private final TextCheck textCheck;

	/** Bucket "folder" isolating voice-message audio from other stored objects. */
	private static final String VOICE_PREFIX = "voice/";
	/** Waveform bar count bounds — a malformed client can't flood the document. */
	private static final int VOICE_MAX_PEAKS = 96;

	/**
	 * Internal lookup with no authorization check. Falls back to the ids the
	 * issue carried before it was moved to another project, so a link shared
	 * under the old key (commit message, e-mail, chat) still resolves.
	 */
	public Issue get(String idOrReadableId) {
		return issues.findById(idOrReadableId)
				.or(() -> issues.findByReadableIdIgnoreCase(idOrReadableId))
				.or(() -> issues.findByFormerReadableIdsContains(
						idOrReadableId == null ? null : idOrReadableId.toUpperCase(java.util.Locale.ROOT)))
				.orElseThrow(() -> ApiException.notFound("issue"));
	}

	/** Internal lookup by canonical id; null when the issue no longer exists. */
	public Issue findOrNull(String id) {
		return id == null ? null : issues.findById(id).orElse(null);
	}

	/** Lookup that enforces the caller is a member of the issue's project (A01). */
	public Issue getForUser(String idOrReadableId, User user) {
		Issue issue = get(idOrReadableId);
		assertAccess(issue, user);
		return issue;
	}

	/** Most issues one bulk change touches; the list's selection bar sends a page at most. */
	public static final int MAX_BULK = 100;

	/**
	 * Applies one change to several issues. Access is settled for all of them before
	 * the first write — one project per distinct project, not one per issue — so a
	 * single issue the caller may not touch refuses the whole request and nothing is
	 * half done, and an issue the caller cannot see answers like one that does not
	 * exist. Each write keeps its history and deadline rules; the people following
	 * those issues get one notice for the whole change rather than one per issue.
	 */
	public List<Issue> updateAll(List<String> ids, java.util.function.Consumer<Issue> mutator, User editor) {
		return updateAll(ids, null, mutator, editor);
	}

	/**
	 * {@link #updateAll(List, java.util.function.Consumer, User)} with a check that runs
	 * against every issue and its project before the first write. A change one issue
	 * cannot take — a state its project's workflow lacks — then refuses the request
	 * instead of failing at issue 37 with 36 already saved.
	 */
	public List<Issue> updateAll(List<String> ids, java.util.function.BiConsumer<Issue, Project> precheck,
			java.util.function.Consumer<Issue> mutator, User editor) {
		Bulk bulk = resolveBulk(ids, editor);
		java.util.Map<String, Project> byId = bulk.projects();
		List<Issue> found = bulk.issues();
		for (Issue issue : found) {
			if (precheck != null) precheck.accept(issue, byId.get(issue.getProjectId()));
			// The one rule apply() reads from the database: a parent that no longer
			// fits refuses here, before anything is saved, not halfway through.
			validateHierarchy(issue);
		}
		java.util.Map<String, List<Issue>> assigned = new java.util.LinkedHashMap<>();
		List<Issue> updated = found.stream()
				.map(issue -> apply(issue, byId.get(issue.getProjectId()), mutator, editor, assigned))
				.toList();
		// One notice per person newly given issues, not one per issue, and nobody
		// told twice: the summary leaves out, for each person, the issues that notice
		// already named, and still counts any other issue of theirs that changed.
		try {
			notifications.notifyIssuesAssigned(assigned, editor);
			java.util.Map<String, Set<String>> told = new java.util.HashMap<>();
			assigned.forEach((userId, given) -> told.put(userId,
					given.stream().map(Issue::getId).collect(java.util.stream.Collectors.toSet())));
			notifications.notifyIssuesChanged(updated, editor, told);
		}
		catch (RuntimeException ex) {
			LOGGER.warn("bulk change notification failed (updates kept)", ex);
		}
		return updated;
	}

	/** The issues of one bulk request and their projects, access already settled. */
	private record Bulk(List<Issue> issues, java.util.Map<String, Project> projects) {
	}

	/**
	 * Loads the issues one bulk request names, each once, at most {@link #MAX_BULK}.
	 * An id that does not exist, or whose project the caller cannot see, answers 404
	 * for the whole request, so nobody learns which of them exist.
	 */
	private Bulk resolveBulk(List<String> ids, User user) {
		List<String> distinct = ids == null ? List.of()
				: ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
		if (distinct.size() > MAX_BULK) {
			throw ApiException.badRequest("error.issue.bulkTooMany", MAX_BULK);
		}
		List<Issue> found = issues.findAllById(distinct);
		if (found.size() != distinct.size()) {
			throw ApiException.notFound("issue");
		}
		java.util.Map<String, Project> byId = new java.util.HashMap<>();
		for (String projectId : found.stream().map(Issue::getProjectId).distinct().toList()) {
			Project project = projects.get(projectId);
			if (!projects.canSee(project, user)) {
				// Somebody every named issue is shared with hears "read only". Anything else
				// answers 404, so a participant cannot probe which other ids exist.
				boolean allShared = found.stream().allMatch(issue -> reach.canSee(issue, user));
				throw allShared ? participantReadOnly() : ApiException.notFound("issue");
			}
			byId.put(projectId, project);
		}
		return new Bulk(found, byId);
	}

	/**
	 * Sets the state, the priority or the assignee of several issues at once. Null
	 * leaves a field alone; an empty {@code assigneeId} clears the assignees. Every
	 * issue is checked before the first write: the state has to be in each project's
	 * workflow, and the assignee has to be an active account that can open each
	 * project, so nobody is handed an issue they cannot see. The writes themselves
	 * are not one transaction; what can refuse is refused before they start.
	 */
	public List<Issue> bulkUpdate(List<String> ids, String state, Issue.Priority priority, String assigneeId,
			User editor) {
		if (state == null && priority == null && assigneeId == null) {
			throw ApiException.badRequest("error.issue.bulkNothingToChange");
		}
		boolean assigning = assigneeId != null && !assigneeId.isBlank();
		Set<String> assignableIn = new HashSet<>();
		return updateAll(ids, (issue, project) -> {
			if (state != null && !project.workflowStateNames().contains(state)) {
				throw ApiException.badRequest("error.issue.unknownState", state);
			}
			// Once per project, however many of its issues are in the request.
			if (assigning && assignableIn.add(project.getId())) {
				assertAssignable(project, List.of(assigneeId));
			}
		}, issue -> {
			if (state != null) issue.setState(state);
			if (priority != null) issue.setPriority(priority);
			if (assigneeId != null) issue.setAssigneeId(assigneeId);
		}, editor);
	}

	/**
	 * Refuses unless every one of {@code userIds} is an active account that can open
	 * {@code project}. An issue's assignee is told about it by name and title, so
	 * handing it to somebody outside the project would tell them what they may not
	 * read.
	 */
	private void assertAssignable(Project project, java.util.Collection<String> userIds) {
		Set<String> allowed = assignable(project, userIds);
		Set<String> refused = new java.util.TreeSet<>(userIds.stream().filter(java.util.Objects::nonNull).toList());
		refused.removeAll(allowed);
		if (!refused.isEmpty()) {
			// Named, so the app can offer to share the issue with them instead (HIN-136). The ids
			// are the caller's own picks; nothing about the project is revealed by echoing them.
			throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "error.issue.assigneeNoAccess",
					Map.of("reason", "assigneeNoAccess", "userIds", String.join(",", refused)));
		}
	}

	/** Those of {@code userIds} who are active and can open {@code project}. */
	private Set<String> assignable(Project project, java.util.Collection<String> userIds) {
		Set<String> active = new HashSet<>();
		for (User user : userRepo.findAllById(new HashSet<>(userIds))) {
			if (user.isActive()) active.add(user.getId());
		}
		return projects.whoCanSee(project, active);
	}

	/**
	 * What a bulk archive did: the named issues as they now are, which of them it
	 * switched, and which of their sub-tasks it switched along with them.
	 */
	public record BulkArchive(List<Issue> issues, List<String> toggledIds, List<String> toggledSubtaskIds) {
	}

	/** Most sub-tasks one bulk archive may name for an undo: a hundred parents' worth. */
	public static final int MAX_BULK_SUBTASKS = 2000;

	/**
	 * Archives or restores several issues at once, with the single route's rules:
	 * any member may, and with {@code cascade} a standard issue takes its sub-tasks
	 * along. Only what actually switches is written, told and logged, in a fixed
	 * number of queries however many issues there are.
	 *
	 * <p>The answer names what it switched, the chosen issues and their sub-tasks
	 * apart. An undo sends exactly those back with {@code cascade} off and the
	 * sub-tasks as {@code subtaskIds}, so a sub-task archived on its own before is
	 * left alone. Those are accepted only as sub-tasks in projects the caller can
	 * open; any other id refuses the request like an unknown one.
	 */
	public BulkArchive archiveAll(List<String> ids, boolean archived, boolean cascade, List<String> subtaskIds,
			User user) {
		// An undo may carry only sub-tasks, when their parents had been archived
		// already; with neither there is nothing to do.
		if ((ids == null || ids.isEmpty()) && (subtaskIds == null || subtaskIds.isEmpty())) {
			throw ApiException.badRequest("error.issue.bulkNothingToChange");
		}
		Bulk bulk = resolveBulk(ids, user);
		List<String> named = bulk.issues().stream().map(Issue::getId).toList();
		List<String> toggled = bulk.issues().stream()
				.filter(issue -> issue.isArchived() != archived).map(Issue::getId).toList();
		List<String> children = new ArrayList<>();
		List<String> parents = bulk.issues().stream()
				.filter(issue -> issue.getType().isStandard()).map(Issue::getId).toList();
		List<String> undoChildren = subtaskIds == null ? List.of()
				: subtaskIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
		if (undoChildren.size() > MAX_BULK_SUBTASKS) {
			throw ApiException.badRequest("error.issue.bulkTooMany", MAX_BULK_SUBTASKS);
		}
		if (!undoChildren.isEmpty()) {
			Query listed = Query.query(Criteria.where("_id").in(objectIds(undoChildren)));
			listed.fields().include("_id").include("projectId").include("type").include("archived");
			List<org.bson.Document> found = mongo.find(listed, org.bson.Document.class,
					mongo.getCollectionName(Issue.class));
			// Each one a sub-task in a project the caller can open, checked per project;
			// anything else answers like an id that does not exist.
			if (found.size() != undoChildren.size()
					|| !found.stream().allMatch(child -> "SUBTASK".equals(child.getString("type")))) {
				throw ApiException.notFound("issue");
			}
			for (String projectId : found.stream().map(child -> child.getString("projectId")).distinct().toList()) {
				Project project = bulk.projects().containsKey(projectId) ? bulk.projects().get(projectId)
						: projects.get(projectId);
				if (!projects.canSee(project, user)) {
					throw ApiException.notFound("issue");
				}
			}
			found.stream().filter(child -> !Boolean.valueOf(archived).equals(child.getBoolean("archived")))
					.forEach(child -> children.add(String.valueOf(child.get("_id"))));
		}
		else if (cascade && !parents.isEmpty()) {
			Query listed = Query.query(Criteria.where("parentId").in(parents).and("archived").ne(archived));
			listed.fields().include("_id");
			for (org.bson.Document child : mongo.find(listed, org.bson.Document.class,
					mongo.getCollectionName(Issue.class))) {
				children.add(String.valueOf(child.get("_id")));
			}
		}
		List<String> all = new ArrayList<>(toggled);
		children.stream().filter(id -> !all.contains(id)).forEach(all::add);
		if (all.isEmpty()) {
			return new BulkArchive(bulk.issues(), List.of(), List.of());
		}
		Update write = archived ? new Update().set("archived", true).set("archivedAt", Instant.now())
				: new Update().set("archived", false).unset("archivedAt");
		mongo.updateMulti(Query.query(Criteria.where("_id").in(objectIds(all))), write, Issue.class);
		List<Issue> now = issues.findAllById(named);
		Set<String> switched = new HashSet<>(all);
		List<Issue> changed = now.stream().filter(issue -> switched.contains(issue.getId())).toList();
		for (Issue issue : changed) {
			audit.event(archived ? AuditAction.ISSUE_ARCHIVED : AuditAction.ISSUE_UNARCHIVED)
					.actor(user).meta("issue", issue.getReadableId()).log();
		}
		try {
			if (!changed.isEmpty()) notifications.notifyIssuesChanged(changed, user, java.util.Map.of());
		}
		catch (RuntimeException ex) {
			LOGGER.warn("bulk archive notification failed (changes kept)", ex);
		}
		return new BulkArchive(now, toggled, children.stream().filter(id -> !toggled.contains(id)).toList());
	}

	/** Ids as stored, for a query that skips the mapping from hex strings to ObjectIds. */
	private static List<Object> objectIds(java.util.Collection<String> ids) {
		return ids.stream()
				.map(id -> org.bson.types.ObjectId.isValid(id) ? (Object) new org.bson.types.ObjectId(id) : id)
				.toList();
	}

	/** True when {@code user} may see the issue (see {@link IssueReach}); never throws. */
	public boolean canAccess(Issue issue, User user) {
		return reach.canSee(issue, user);
	}

	/**
	 * Throws 403 unless {@code user} may see the issue: a member of its project, through a team,
	 * or somebody it is shared with.
	 */
	private void assertAccess(Issue issue, User user) {
		if (!reach.canSee(issue, user)) {
			throw ApiException.forbidden("error.project.notMember");
		}
	}

	/**
	 * Throws unless {@code user} may change the issue, which takes reaching its project: 403
	 * {@code participantReadOnly} for somebody it is only shared with, 403 {@code notMember} for
	 * anyone else.
	 */
	public void assertCanEdit(Issue issue, User user) {
		if (reach.isParticipantOnly(issue, user)) {
			throw participantReadOnly();
		}
		projects.assertMember(projects.get(issue.getProjectId()), user);
	}

	/** Whether {@code user} sees {@code issue} only because it is shared with them. */
	public boolean isParticipantOnly(Issue issue, User user) {
		return reach.isParticipantOnly(issue, user);
	}

	private static ApiException participantReadOnly() {
		return ApiException.forbidden("error.issue.participantReadOnly");
	}

	/**
	 * Who hears about the {@code @}-mentions in a freshly created issue's body.
	 * A copy needs its own answer: the text is not new, so nobody named in it was
	 * named <em>now</em>, and telling five people they were mentioned because
	 * somebody duplicated a well-documented ticket is five notifications about
	 * nothing that changed for them.
	 */
	public enum Mentions {
		/** Ordinary creation — everyone named in the body is told they were named. */
		NOTIFY,
		/** The body is a copy of an existing issue's; stay quiet. */
		SUPPRESS
	}

	/**
	 * Creates an issue somebody wrote: an assignee who cannot open the project is
	 * refused, so the person creating it hears about it rather than finding the
	 * issue unassigned. Copies, which may carry people the project lacks, use
	 * {@link #create(Issue, User, Mentions)}, which leaves them out quietly.
	 */
	public Issue create(Issue issue, User author) {
		if (author == null) {
			return create(issue, null, Mentions.NOTIFY);
		}
		Project project = projects.get(issue.getProjectId());
		projects.assertMember(project, author);
		if (issue.getAssigneeIds() != null && !issue.getAssigneeIds().isEmpty()) {
			assertAssignable(project, issue.getAssigneeIds());
		}
		// What somebody wrote is checked; a copy is a copy of what was checked already.
		TextCheck.Verdicts texts = textCheck.require(
				new TextCheck.Entry(TextField.ISSUE_TITLE, issue.getTitle(), null),
				new TextCheck.Entry(TextField.ISSUE_DESCRIPTION, issue.getDescription(), null));
		Issue saved = createIn(project, issue, author, Mentions.NOTIFY);
		textFound(saved, texts);
		return saved;
	}

	/** Hands what the text check found in [saved]'s title and description to moderation. */
	private void textFound(Issue saved, TextCheck.Verdicts texts) {
		textCheck.afterSave(new ContentRef(ContentKind.ISSUE, saved.getId(), null, saved.getProjectId()), texts);
	}

	/**
	 * The one creation path. Everything that makes an issue an issue happens here
	 * — the project-scoped number, the workflow state, the hierarchy check, the
	 * rank, the CREATED activity — so a second caller with its own persistence is
	 * how numbering and history drift apart. [mentions] is the only lever a
	 * caller gets over it.
	 */
	public Issue create(Issue issue, User author, Mentions mentions) {
		Project project = projects.get(issue.getProjectId());
		if (author != null) {
			projects.assertMember(project, author); // only project members may add issues (A01)
		}
		return createIn(project, issue, author, mentions);
	}

	/** {@link #create(Issue, User, Mentions)} in [project], read already, once membership is settled. */
	private Issue createIn(Project project, Issue issue, User author, Mentions mentions) {
		// The builder sets the list fields directly; normalise so the primary
		// assigneeId is in sync and both lists are de-duped and blank-stripped.
		issue.setAssigneeIds(issue.getAssigneeIds());
		issue.setTags(issue.getTags());
		// Nobody is handed an issue in a project they cannot open. Dropped rather than
		// refused: a copy or a template may carry people the new project does not have.
		if (!issue.getAssigneeIds().isEmpty()) {
			Set<String> allowed = assignable(project, issue.getAssigneeIds());
			issue.setAssigneeIds(issue.getAssigneeIds().stream().filter(allowed::contains).toList());
		}
		// A new issue holds to the label limits, a copy as much as one written by hand.
		IssueLabels.check(List.of(), issue.getTags());
		assignIssueNumber(issue, project);
		if (issue.getState() == null || !project.workflowStateNames().contains(issue.getState())) {
			issue.setState(project.workflowStateNames().get(0));
		}
		// An issue created straight into a sprint belongs on the sprint board, not
		// in the backlog — start it in the first working state.
		if (issue.getSprintId() != null && !issue.getSprintId().isBlank()) {
			promoteFromBacklog(issue, project);
		}
		if (author != null) {
			issue.setReporterId(author.getId());
		}
		validateHierarchy(issue);
		issue.setRank(Instant.now().toEpochMilli());
		// Before the write, so an issue created with an offset arrives with its date already
		// filled in rather than a beat later.
		deadlines.resolveDates(issue, project);
		Issue saved = saveWithNumberRetry(issue, project);
		mergeProjectLabels(project, saved.getTags());
		activities.save(IssueActivity.builder()
				.issueId(saved.getId())
				.actorId(author != null ? author.getId() : null)
				.field(IssueActivity.Field.CREATED)
				.build());
		// Notify every assignee (except the creator) that the issue is theirs.
		notifications.notifyAssigned(saved, author, saved.getAssigneeIds());
		// Ping anyone @-mentioned in the freshly written description — unless the
		// description was copied from somewhere, in which case nothing about their
		// mention is new.
		if (mentions == Mentions.NOTIFY) {
			notifications.notifyNewMentions(saved, author, null, saved.getDescriptionDoc());
		}
		return saved;
	}

	/** The ticket an inbound e-mail created, if any — for mailbox reprocessing. */
	public Optional<Issue> findByInboundMessageId(String inboundMessageId) {
		return issues.findByInboundMessageId(inboundMessageId);
	}

	/**
	 * Overwrites an e-mail-ingested issue's description with a freshly parsed body,
	 * used by the mailbox reprocess repair. Deliberately bypasses the {@link #update}
	 * pipeline: this is a mechanical re-derivation of existing content, not a user
	 * edit, so it records no activity and fires no mention/assignment notifications.
	 */
	public Issue replaceIngestedDescription(String id, RichText description) {
		Issue issue = get(id);
		// Parsing the mail again must not bring back what moderation removed (HIN-169).
		if (IssueContentSurface.isRemoved(issue, IssueContentSurface.DESCRIPTION)) {
			return issue;
		}
		// Nor what the text check refuses now (HIN-176): the description stays as it was.
		if (textCheck.verdict(description.text(), TextField.ISSUE_DESCRIPTION, issue.getDescription()).blocked()) {
			LOGGER.info("Reprocessed description of issue {} is refused by the text check and was not replaced",
					issue.getId());
			return issue;
		}
		issue.setDescription(description.text());
		issue.setDescriptionDoc(description.doc());
		return issues.save(issue);
	}

	/**
	 * Records whether the sender of ingested issue [id] is verified (HIN-181), and when it is not,
	 * [unverified] says why.
	 */
	public void noteSenderVerified(String id, boolean verified, Issue.SenderUnverified unverified) {
		Update update = Update.update("senderVerified", verified);
		if (verified || unverified == null) {
			update.unset("senderUnverifiedReason");
		}
		else {
			update.set("senderUnverifiedReason", unverified);
		}
		mongo.updateFirst(Query.query(Criteria.where("_id").is(id)), update, Issue.class);
	}

	/**
	 * Notes the attachments of an ingested mail that the gate refused on issue [id], and gives it
	 * [description], which says so, unless the text check refuses that (see
	 * {@link #replaceIngestedDescription}).
	 */
	public void noteRefusedAttachments(String id, List<Issue.RefusedAttachment> refused, RichText description) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(id)), Update.update("refusedAttachments", refused),
				Issue.class);
		replaceIngestedDescription(id, description);
	}

	/** Reserves the next project-scoped number and sets the readable id. */
	private void assignIssueNumber(Issue issue, Project project) {
		long number = projects.nextIssueNumber(project.getId());
		issue.setNumberInProject(number);
		issue.setReadableId(project.getKey() + "-" + number);
	}

	/**
	 * Saves the issue, self-healing a stale project {@code issueCounter}. If the
	 * unique (projectId, numberInProject) index rejects the insert — which means
	 * the counter had fallen behind the real data — the counter is bumped to the
	 * actual maximum and a fresh number is assigned once before giving up.
	 */
	private Issue saveWithNumberRetry(Issue issue, Project project) {
		try {
			return issues.save(issue);
		}
		catch (org.springframework.dao.DuplicateKeyException collision) {
			long maxExisting = issues
					.findTopByProjectIdOrderByNumberInProjectDesc(project.getId())
					.map(Issue::getNumberInProject)
					.orElse(0L);
			projects.ensureIssueCounterAtLeast(project.getId(), maxExisting);
			assignIssueNumber(issue, project);
			return issues.save(issue);
		}
	}

	public Issue update(String id, java.util.function.Consumer<Issue> mutator, User editor) {
		Issue issue = get(id);
		if (editor != null) {
			assertCanEdit(issue, editor);
		}
		return apply(issue, projects.get(issue.getProjectId()), mutator, editor, null);
	}

	/**
	 * The body of {@link #update}, for an issue whose access is already settled and
	 * whose project is already loaded. {@code announce} false leaves out the change
	 * summary to watchers and stakeholders, for a caller that sends one summary for
	 * many issues instead; mentions and new assignments are still told one by one,
	 * since each is about that issue.
	 */
	private Issue apply(Issue issue, Project project, java.util.function.Consumer<Issue> mutator, User editor,
			java.util.Map<String, List<Issue>> assignedOut) {
		boolean announce = assignedOut == null;
		Issue before = snapshot(issue);
		Set<String> previousAssignees = new HashSet<>(
				issue.getAssigneeIds() != null ? issue.getAssigneeIds() : List.of());
		String previousSprint = issue.getSprintId();
		mutator.accept(issue);
		// Only what changed is judged, against what was stored (HIN-176). A write of the server's
		// own, without an editor, is not.
		TextCheck.Verdicts texts = editor == null ? new TextCheck.Verdicts(Map.of()) : textCheck.require(
				TextCheck.Entry.ifChanged(TextField.ISSUE_TITLE, issue.getTitle(), before.getTitle()),
				TextCheck.Entry.ifChanged(TextField.ISSUE_DESCRIPTION, issue.getDescription(),
						before.getDescription()));
		IssueLabels.check(before.getTags(), issue.getTags());
		// Only people who can open the project may be handed one of its issues. The
		// bulk path checked its one assignee per project already.
		if (announce) {
			Set<String> added = new HashSet<>(issue.getAssigneeIds() != null ? issue.getAssigneeIds() : List.of());
			added.removeAll(previousAssignees);
			if (!added.isEmpty()) assertAssignable(project, added);
		}
		validateHierarchy(issue);

		// Keep the issue's state in step with its sprint membership:
		//  • pulled into a sprint  → advance out of Backlog (it's now on the board);
		//  • returned to backlog   → drop back to the Backlog state.
		boolean hadSprint = previousSprint != null && !previousSprint.isBlank();
		boolean hasSprint = issue.getSprintId() != null && !issue.getSprintId().isBlank();
		if (!hadSprint && hasSprint) {
			promoteFromBacklog(issue, project);
		}
		else if (hadSprint && !hasSprint) {
			demoteToBacklog(issue, project);
		}
		if (!project.workflowStateNames().contains(issue.getState())) {
			throw ApiException.badRequest("error.issue.unknownState", issue.getState());
		}
		boolean nowResolved = project.getResolvedStates().contains(issue.getState());
		issue.setResolvedAt(nowResolved
				? (issue.getResolvedAt() != null ? issue.getResolvedAt() : Instant.now())
				: null);

		// The offset is the rule and the date is its result, so the result is written here on
		// every save rather than computed by each reader. An issue whose date somebody typed has
		// had its offset cleared by then and is left alone.
		deadlines.resolveDates(issue, project);
		// A removed title or description written anew shows the new words again (HIN-169).
		IssueContentSurface.markRewritten(before, issue);
		Issue saved = issues.save(issue);
		textFound(saved, texts);
		mergeProjectLabels(project, saved.getTags());
		recordChanges(before, saved, editor);
		// Ping anyone newly @-mentioned in the description (existing mentions on an
		// unrelated edit are not re-notified), and collect everyone this save has
		// already interrupted with a more specific notice, so the change summary
		// below skips them. Being told "you were assigned" and "the assignee
		// changed" for the same click is noise, not thoroughness.
		Set<String> notified = new HashSet<>(notifications.notifyNewMentions(saved, editor,
				before.getDescriptionDoc(), saved.getDescriptionDoc()));
		Set<String> newlyAssigned = new HashSet<>(
				saved.getAssigneeIds() != null ? saved.getAssigneeIds() : List.of());
		newlyAssigned.removeAll(previousAssignees);
		if (!newlyAssigned.isEmpty()) {
			if (announce) {
				notifications.notifyAssigned(saved, editor, newlyAssigned);
			}
			else {
				newlyAssigned.forEach(userId -> assignedOut.computeIfAbsent(userId, k -> new ArrayList<>()).add(saved));
			}
			notified.addAll(newlyAssigned);
		}
		// One notice per save, summarising everything that moved — replacing the
		// if/else chain where an assignment silently suppressed a state change and
		// a due date, a priority or a sprint moved in total silence.
		//
		// Best-effort, like every other fan-out here: the issue is already saved,
		// and the chain behind this call reaches the mail layer and the digest
		// queue. A failure there must not come back to the editor as a 500 for a
		// write that succeeded — nor rob the recipients after it in the fan-out.
		if (announce) {
			try {
				notifications.notifyUpdated(saved, IssueChangeDiff.between(before, saved), editor,
						notified);
			}
			catch (RuntimeException ex) {
				LOGGER.warn("change notification failed for issue {} (update kept)", saved.getId(), ex);
			}
		}
		return saved;
	}

	/**
	 * Enforces the Epic → standard → sub-task hierarchy (see {@link Issue.Type}):
	 * an epic never has a parent, a sub-task always does, a standard issue parents
	 * to an epic, and a sub-task parents to a standard issue. The parent must live
	 * in the same project, and a type change may not strand an existing child.
	 */
	private void validateHierarchy(Issue issue) {
		Issue.Type type = issue.getType();
		String parentId = issue.getParentId();
		boolean hasParent = parentId != null && !parentId.isBlank();

		if (type.isEpic() && hasParent) {
			throw ApiException.badRequest("error.issue.epicNoParent");
		}
		if (type.isSubtask() && !hasParent) {
			throw ApiException.badRequest("error.issue.subtaskNeedsParent");
		}
		if (hasParent) {
			if (parentId.equals(issue.getId())) {
				throw ApiException.badRequest("error.issue.parentSelf");
			}
			Issue parent = get(parentId);
			if (!Objects.equals(parent.getProjectId(), issue.getProjectId())) {
				throw ApiException.badRequest("error.issue.parentOtherProject");
			}
			boolean parentOk = type.isSubtask()
					? parent.getType().isStandard()
					: parent.getType().isEpic();
			if (!parentOk) {
				throw ApiException.badRequest("error.issue.parentWrongType", parent.getReadableId());
			}
		}
		// A type change must keep every existing child link legal: sub-tasks need a
		// standard parent, standard children need an epic parent.
		if (issue.getId() != null) {
			for (Issue child : issues.findByParentId(issue.getId())) {
				boolean stillOk = child.getType().isSubtask()
						? type.isStandard()
						: type.isEpic();
				if (!stillOk) {
					throw ApiException.badRequest("error.issue.typeChangeHasChildren");
				}
			}
		}
	}

	/** A workflow state counts as "backlog" by its conventional name. */
	private static boolean isBacklogState(String state) {
		return state != null && state.equalsIgnoreCase("backlog");
	}

	/** If [issue] sits in a backlog state, advances it to the first non-backlog
	 * workflow state (e.g. Backlog → Open) so it appears on the sprint board. */
	private void promoteFromBacklog(Issue issue, Project project) {
		if (!isBacklogState(issue.getState())) {
			return;
		}
		for (String state : project.workflowStateNames()) {
			if (!isBacklogState(state)) {
				issue.setState(state);
				return;
			}
		}
	}

	/** Returns an issue to the Backlog state when it leaves a sprint, when the
	 * project actually has a backlog state. */
	private void demoteToBacklog(Issue issue, Project project) {
		if (isBacklogState(issue.getState())) {
			return;
		}
		for (String state : project.workflowStateNames()) {
			if (isBacklogState(state)) {
				issue.setState(state);
				return;
			}
		}
	}

	/**
	 * Hard delete — restricted to project leads and Team-Admins
	 * of a team owning the project (see {@link ProjectService#canDeleteIssues}).
	 * Regular members must archive instead.
	 */
	public void delete(String id, User user) {
		Issue issue = get(id);
		assertCanEdit(issue, user);
		Project project = projects.get(issue.getProjectId());
		if (!projects.canDeleteIssues(project, user)) {
			throw ApiException.forbidden("error.issue.deleteForbidden");
		}
		DeletedContent.Request deletion = deleted.begin();
		deleteChecked(issue, user, deletion);
		deletion.finish();
	}

	/**
	 * Hard-deletes several issues at once, with the single delete's rules. All or
	 * nothing on access: every project is checked before the first issue goes, so
	 * one issue the caller may not delete refuses the whole request, and one they
	 * cannot see answers like one that does not exist. Sub-tasks whose parent is in
	 * the same request go with that parent. Returns how many issues were named and
	 * deleted.
	 */
	public int deleteAll(List<String> ids, User user) {
		Bulk bulk = resolveBulk(ids, user);
		List<Issue> found = bulk.issues();
		for (Project project : bulk.projects().values()) {
			if (!projects.canDeleteIssues(project, user)) {
				throw ApiException.forbidden("error.issue.deleteForbidden");
			}
		}
		java.util.Set<String> gone = new java.util.HashSet<>();
		// One release of the objects and one scrub for the whole request, however many issues it deletes.
		DeletedContent.Request deletion = deleted.begin();
		for (Issue issue : found) {
			if (gone.contains(issue.getId())) continue;
			gone.addAll(deleteChecked(issue, user, deletion));
		}
		deletion.finish();
		return found.size();
	}

	/**
	 * Deletes an issue whose access is already settled, with what hangs off it: comments,
	 * history, links, the files of its attachments and the audio of its voice messages. The files
	 * and the copies of its words are left to [deletion], which settles them at the end of the
	 * request. Returns the ids it removed: the issue and any sub-tasks that went with it.
	 */
	private java.util.Set<String> deleteChecked(Issue issue, User user, DeletedContent.Request deletion) {
		java.util.Set<String> removed = new java.util.HashSet<>();
		if (issue.getType().isEpic()) {
			// Standard children survive as top-level issues — just drop the epic link.
			mongo.updateMulti(new Query(Criteria.where("parentId").is(issue.getId())),
					new Update().unset("parentId"), Issue.class);
		}
		else if (issue.getType().isStandard()) {
			// Sub-tasks can't exist without their parent → cascade-delete them.
			for (Issue child : issues.findByParentId(issue.getId())) {
				freeVoiceBlobs(child, deletion);
				deletion.attachmentsOf(child);
				deletion.copiesOf(DeletedContent.sourceOf(child));
				comments.deleteByIssueId(child.getId());
				activities.deleteByIssueId(child.getId());
				workItems.detachFromIssue(child.getId());
				deleteLinksOf(child.getId());
				issues.delete(child);
				removed.add(child.getId());
			}
		}
		freeVoiceBlobs(issue, deletion);
		// The files went nowhere before (HIN-169): the issue was deleted, its objects stayed.
		deletion.attachmentsOf(issue);
		deletion.copiesOf(DeletedContent.sourceOf(issue));
		comments.deleteByIssueId(issue.getId());
		activities.deleteByIssueId(issue.getId());
		// Logged time outlives the issue: the hours were worked and the project
		// keeps them, so the entries are detached from the issue, not deleted.
		workItems.detachFromIssue(issue.getId());
		deleteLinksOf(issue.getId());
		issues.delete(issue);
		removed.add(issue.getId());
		audit.event(AuditAction.ISSUE_DELETED).actor(user)
				.meta("issue", issue.getReadableId()).log();
		return removed;
	}

	/**
	 * Archives or restores an issue (soft delete). Open to every project member
	 * — the safe alternative to the role-gated hard {@link #delete}. Sub-tasks
	 * can't stand alone, so a standard issue takes its sub-tasks along.
	 */
	public Issue setArchived(String id, boolean archived, User user) {
		Issue issue = get(id);
		assertCanEdit(issue, user);
		if (issue.isArchived() == archived) return issue;
		Issue saved = archiveChecked(issue, archived, archived ? Instant.now() : null);
		// Archiving does not go through update(), so it has to raise its own notice
		// — and it is the change a watcher most needs to hear about: the issue they
		// subscribed to has just disappeared from every list they look at.
		// Best-effort for the same reason update() is: the archival is already
		// committed and a mail failure must not report it as having failed.
		try {
			notifications.notifyUpdated(saved, IssueChangeDiff.archiveChange(archived), user);
		}
		catch (RuntimeException ex) {
			LOGGER.warn("archive notification failed for issue {} (archival kept)", saved.getId(), ex);
		}
		audit.event(archived ? AuditAction.ISSUE_ARCHIVED : AuditAction.ISSUE_UNARCHIVED)
				.actor(user).meta("issue", saved.getReadableId()).log();
		return saved;
	}

	/** Archives or restores an issue whose access is settled, its sub-tasks with it. */
	private Issue archiveChecked(Issue issue, boolean archived, Instant at) {
		if (issue.getType().isStandard()) {
			for (Issue child : issues.findByParentId(issue.getId())) {
				if (child.isArchived() != archived) {
					child.setArchived(archived);
					child.setArchivedAt(at);
					issues.save(child);
				}
			}
		}
		issue.setArchived(archived);
		issue.setArchivedAt(at);
		return issues.save(issue);
	}

	/** Per-user capabilities on an issue, for the client's archive/delete UI. */
	public record Permissions(boolean canDelete) {
	}

	public Permissions permissionsOf(String id, User user) {
		Issue issue = get(id);
		assertAccess(issue, user);
		if (reach.isParticipantOnly(issue, user)) {
			return new Permissions(false);
		}
		return new Permissions(projects.canDeleteIssues(projects.get(issue.getProjectId()), user));
	}

	/**
	 * Removes every issue link touching {@code issueId} (either end) so a deleted
	 * issue leaves no dangling links, and pings the issue on the other end of each
	 * so its open detail view drops the stale row live.
	 */
	private void deleteLinksOf(String issueId) {
		List<IssueLink> touching = links.findBySourceIdOrTargetId(issueId, issueId);
		if (touching.isEmpty()) return;
		for (IssueLink link : touching) {
			String other = link.getSourceId().equals(issueId)
					? link.getTargetId() : link.getSourceId();
			linkEvents.publishChanged(other);
		}
		links.deleteAll(touching);
	}

	/**
	 * Hands the audio blobs backing an issue's voice comments to [deletion] before the bulk
	 * {@code deleteByIssueId} drops those rows — otherwise the S3 objects
	 * orphan forever. Best-effort (storage.delete logs on failure).
	 */
	private void freeVoiceBlobs(Issue issue, DeletedContent.Request deletion) {
		if (!storage.isConfigured()) {
			return;
		}
		List<IssueComment> voice = mongo.find(
				Query.query(Criteria.where("issueId").is(issue.getId())
						.and("voice.objectKey").exists(true).ne(null)),
				IssueComment.class);
		for (IssueComment c : voice) {
			deletion.voiceOf(issue, c);
		}
	}

	// ── hierarchy ───────────────────────────────────────────────────────────

	/** Breadcrumb ancestors (root → immediate parent) plus direct children. */
	public record Hierarchy(List<Issue> ancestors, List<Issue> children) {
	}

	public Hierarchy hierarchyOf(String idOrReadableId, User user) {
		Issue issue = getForUser(idOrReadableId, user);
		return hierarchyOf(issue, reach.isParticipantOnly(issue, user), user);
	}

	/** The hierarchy of an issue whose access is settled; see {@link #hierarchyOf(String, User)}. */
	private Hierarchy hierarchyOf(Issue issue, boolean participantOnly, User user) {
		LinkedList<Issue> ancestors = new LinkedList<>();
		String parentId = issue.getParentId();
		int guard = 0; // cycle guard — the hierarchy is at most 3 levels deep
		while (parentId != null && !parentId.isBlank() && guard++ < 5) {
			Issue parent = issues.findById(parentId).orElse(null);
			if (parent == null) break;
			ancestors.addFirst(parent);
			parentId = parent.getParentId();
		}
		List<Issue> children = new ArrayList<>(issues.findByParentId(issue.getId()));
		children.sort(Comparator.comparingLong(Issue::getNumberInProject));
		if (participantOnly) {
			// Somebody the issue is shared with sees of its family only what is shared with them
			// too; the rest of the project stays out of sight, the detail still opens.
			ancestors.removeIf(other -> !IssueReach.isParticipant(other, user.getId()));
			children.removeIf(other -> !IssueReach.isParticipant(other, user.getId()));
			return new Hierarchy(
					ancestors.stream().map(other -> participantView(other, user.getId())).toList(),
					children.stream().map(other -> participantView(other, user.getId())).toList());
		}
		return new Hierarchy(ancestors, children);
	}

	/**
	 * Populate the transient {@link Issue#getSubtaskCount()} /
	 * {@link Issue#getSubtaskDoneCount()} on each given issue with a count of its
	 * DIRECT children, so board cards and issue-list rows can show a sub-task
	 * indicator (and done/total progress) without a per-card follow-up request.
	 *
	 * <p>One index-backed {@code parentId $in} query covers the whole batch.
	 * "Done" mirrors the client's {@code _childDone}: the child's state is one of
	 * its project's {@code resolvedStates}, or it carries a {@code resolvedAt}.
	 * Every listed issue is stamped (0/0 when it has no children) so the client
	 * can rely on the field's presence. This performs no authorization — call it
	 * only on issue sets the caller has already access-filtered.
	 */
	public void enrichSubtaskCounts(List<Issue> parents) {
		if (parents == null || parents.isEmpty()) return;
		stamp(parents, subtaskTallies(parents, Map.of()));
	}

	/**
	 * {@link #enrichSubtaskCounts(List)} within [maxTime], after which the database gives up on the read,
	 * with the [resolvedStates] of the projects a caller holds already.
	 */
	public void enrichSubtaskCounts(List<Issue> parents, Map<String, ? extends Collection<String>> resolvedStates,
			Duration maxTime) {
		if (parents == null || parents.isEmpty()) return;
		stamp(parents, subtaskTallies(parents, resolvedStates, maxTime));
	}

	private static void stamp(List<Issue> parents, Map<String, SubtaskTally> tallies) {
		for (Issue parent : parents) {
			SubtaskTally tally = tallies.getOrDefault(parent.getId(), SubtaskTally.NONE);
			parent.setSubtaskCount(tally.total());
			parent.setSubtaskDoneCount(tally.done());
		}
	}

	/** A parent's direct children: how many there are, and how many of them are done. */
	public record SubtaskTally(int total, int done) {

		/** A parent without children. */
		public static final SubtaskTally NONE = new SubtaskTally(0, 0);
	}

	/**
	 * The direct children of [parents], counted, in one index-backed {@code parentId $in} query
	 * that reads only the four fields the count needs. A child counts while it is active and in its
	 * parent's project: a hierarchy stays within one project, and a child left behind when its
	 * parent moved belongs to a project a viewer of the parent may not see. A parent without
	 * children is absent from the map. "Done" is defined as in {@link #enrichSubtaskCounts}, and
	 * like it this performs no authorization. [resolvedStates] names the resolved states of the
	 * projects a caller holds already; any other project is looked up.
	 */
	public Map<String, SubtaskTally> subtaskTallies(Collection<Issue> parents,
			Map<String, ? extends Collection<String>> resolvedStates) {
		return countChildren(parents, resolvedStates, UnaryOperator.identity());
	}

	/**
	 * {@link #subtaskTallies(Collection, Map)} within [maxTime], after which the database gives up on
	 * the read: a board counts the children of its cards within the time of its request.
	 */
	public Map<String, SubtaskTally> subtaskTallies(Collection<Issue> parents,
			Map<String, ? extends Collection<String>> resolvedStates, Duration maxTime) {
		return countChildren(parents, resolvedStates, query -> query.maxTime(maxTime));
	}

	/** The tallies of {@link #subtaskTallies(Collection, Map)}, their one read [limited] as the caller asks. */
	private Map<String, SubtaskTally> countChildren(Collection<Issue> parents,
			Map<String, ? extends Collection<String>> resolvedStates, UnaryOperator<Query> limited) {
		Map<String, String> projectOf = new HashMap<>();
		for (Issue parent : parents) {
			if (parent.getId() != null && parent.getProjectId() != null) {
				projectOf.put(parent.getId(), parent.getProjectId());
			}
		}
		if (projectOf.isEmpty()) return Map.of();

		Query query = limited.apply(
				Query.query(Criteria.where("parentId").in(projectOf.keySet()).and("archived").ne(true)));
		query.fields().include("parentId", "projectId", "state", "resolvedAt");
		Map<String, int[]> byParent = new HashMap<>(); // parentId -> [total, done]
		Map<String, Set<String>> resolvedByProject = new HashMap<>();
		// Read as plain documents: nothing here needs an Issue built, only four values.
		for (org.bson.Document child : mongo.find(query, org.bson.Document.class,
				mongo.getCollectionName(Issue.class))) {
			String parentId = child.getString("parentId");
			String projectId = child.getString("projectId");
			if (projectId == null || !projectId.equals(projectOf.get(parentId))) {
				continue;
			}
			int[] tally = byParent.computeIfAbsent(parentId, k -> new int[2]);
			tally[0]++;
			Set<String> resolved = resolvedByProject.computeIfAbsent(projectId,
					pid -> resolvedStates.containsKey(pid) ? new HashSet<>(resolvedStates.get(pid))
							: projects.findOptional(pid)
									.map(p -> new HashSet<>(p.getResolvedStates()))
									.orElseGet(HashSet::new));
			String state = child.getString("state");
			boolean done = (state != null && resolved.contains(state))
					|| child.get("resolvedAt") != null;
			if (done) tally[1]++;
		}
		Map<String, SubtaskTally> tallies = new HashMap<>();
		byParent.forEach((parentId, tally) -> tallies.put(parentId, new SubtaskTally(tally[0], tally[1])));
		return tallies;
	}

	// ── aggregate detail (first-paint bootstrap) ─────────────────────────────

	/**
	 * Everything the issue-detail view needs for first paint, composed in ONE
	 * server round-trip instead of the client firing ~13 separate GETs (issue,
	 * comments, pinned, activity, work items, project, hierarchy, permissions,
	 * sprints and the full user directory). Native apps (HTTP/1.1, no
	 * multiplexing, WAN latency) paid a TLS handshake per fanned-out request,
	 * which is what made issue-open slow and intermittently fail; the web build
	 * hid it behind HTTP/2 multiplexing on the LAN.
	 *
	 * <p>Every sub-part reuses the standalone service methods, so the SAME
	 * per-resource authorization applies (defense in depth). Comments/activity
	 * carry only page 0 — "load more" keeps using the paged endpoints. The
	 * returned users are the minimal set the view actually references (assignees,
	 * reporters, comment authors + reactors, activity actors, hierarchy people),
	 * not the whole organization directory.
	 */
	public record IssueDetail(
			Issue issue,
			Project project,
			PageSlice<IssueComment> comments,
			List<IssueComment> pinnedComments,
			PageSlice<IssueActivity> activity,
			/** The newest {@link #DETAIL_WORK_ITEMS}; {@code workItemsTotal} says how many there are. */
			List<WorkItem> workItems,
			long workItemsTotal,
			Hierarchy hierarchy,
			List<Sprint> sprints,
			List<DetailUser> users,
			boolean canDelete,
			Participation participation) {

		/**
		 * Slim {@code {content, totalElements}} slice mirroring Spring Data's
		 * {@code Page} JSON so the client's existing page parsers work unchanged.
		 */
		public record PageSlice<T>(List<T> content, long totalElements) {
			static <T> PageSlice<T> of(Page<T> page) {
				return new PageSlice<>(page.getContent(), page.getTotalElements());
			}
		}
	}

	/** How many work items the detail carries; the rest is paged in on demand. */
	public static final int DETAIL_WORK_ITEMS = 50;

	public IssueDetail detail(String idOrReadableId, int commentSize, String commentSort,
			int activitySize, User user) {
		// One access check and one read of the issue and its project for the whole view; the
		// parts below are the standalone reads without their own gate.
		Issue issue = getForUser(idOrReadableId, user);
		String id = issue.getId();
		Project project = projects.get(issue.getProjectId());
		boolean participantOnly = !projects.canSee(project, user);
		Page<IssueComment> commentPage = commentsOf(id, 0, commentSize, commentSort);
		List<IssueComment> pinned = pinnedComments(id);
		Page<IssueActivity> activityPage = participantOnly
				? participantHistory(id, 0, activitySize, user.getId())
				: activityOf(id, 0, activitySize);
		Hierarchy hierarchy = hierarchyOf(issue, participantOnly, user);
		List<DetailUser> dirUsers = referencedUsers(issue, participantOnly,
				commentPage.getContent(), pinned, activityPage.getContent(), hierarchy);
		if (participantOnly) {
			// Somebody the issue is shared with reads the issue, not the project: none of its
			// people, sprints or logged hours (who worked how long is the members' business).
			return new IssueDetail(withImageTrust(participantView(issue, user.getId()), user), project.publicView(),
					IssueDetail.PageSlice.of(commentPage), pinned,
					IssueDetail.PageSlice.of(activityPage), List.of(), 0, hierarchy, List.of(), dirUsers, false,
					Participation.PARTICIPANT);
		}
		Page<WorkItem> items = workItems.findByIssueId(id,
				PageRequest.of(0, DETAIL_WORK_ITEMS, WorkItemRepository.NEWEST_FIRST));
		List<Sprint> sprintList = sprintsForProject(project.getId());
		boolean canDelete = projects.canDeleteIssues(project, user);
		return new IssueDetail(withImageTrust(issue, user), project, IssueDetail.PageSlice.of(commentPage), pinned,
				IssueDetail.PageSlice.of(activityPage), items.getContent(), items.getTotalElements(),
				hierarchy, sprintList, dirUsers, canDelete, Participation.MEMBER);
	}

	/**
	 * How the caller stands to an issue: a member of its project, or somebody it is shared with.
	 * Only members add and remove participants; a participant may only leave.
	 */
	public record Participation(Role role, boolean canManageParticipants) {

		public static final Participation MEMBER = new Participation(Role.MEMBER, true);
		public static final Participation PARTICIPANT = new Participation(Role.PARTICIPANT, false);

		public enum Role { MEMBER, PARTICIPANT }
	}

	/**
	 * A person the detail view names, with whether they can open the issue: the app warns before
	 * a comment mentions somebody who would never see it. The keys of
	 * {@link UserController.DirectoryUser} plus {@code canSeeIssue}.
	 */
	public record DetailUser(String id, String username, String displayName, String avatarUrl,
			String title, String pronouns, boolean canSeeIssue) {

		static DetailUser of(User user, boolean canSeeIssue) {
			return new DetailUser(user.getId(), user.getUsername(), user.getDisplayName(),
					user.getAvatarUrl(), user.getTitle(), user.getPronouns(), canSeeIssue);
		}
	}


	/**
	 * Non-archived sprints across every board spanning the project, de-duplicated
	 * — mirrors the client's old boards→sprints fan-out in a single call. The
	 * caller has already been asserted a member of {@code project}.
	 */
	private List<Sprint> sprintsForProject(String projectId) {
		List<Sprint> out = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (AgileBoard board : boardRepo.findByProjectIdsContains(projectId)) {
			for (Sprint sprint : sprintRepo.findByBoardIdOrderByStartDateDesc(board.getId())) {
				if (!sprint.isArchived() && seen.add(sprint.getId())) out.add(sprint);
			}
		}
		return out;
	}

	/**
	 * The minimal user directory the detail view references, so an issue open
	 * never ships the whole org over the wire.
	 */
	private List<DetailUser> referencedUsers(Issue issue, boolean participantOnly,
			List<IssueComment> commentPage, List<IssueComment> pinned,
			List<IssueActivity> activityPage, Hierarchy hierarchy) {
		Set<String> ids = new HashSet<>();
		if (issue.getAssigneeIds() != null) ids.addAll(issue.getAssigneeIds());
		ids.add(issue.getReporterId());
		List<IssueComment> allComments = new ArrayList<>(commentPage);
		allComments.addAll(pinned);
		for (IssueComment c : allComments) {
			ids.add(c.getAuthorId());
			if (c.getReactions() != null) {
				for (IssueComment.Reaction r : c.getReactions()) ids.add(r.getUserId());
			}
		}
		for (IssueActivity a : activityPage) {
			ids.add(a.getActorId());
			// A share names a person by id; the history reads "… shared it with Helen".
			if (a.getField() == IssueActivity.Field.PARTICIPANT_ADDED
					|| a.getField() == IssueActivity.Field.PARTICIPANT_REMOVED) {
				ids.add(a.getFromValue());
				ids.add(a.getToValue());
			}
		}
		List<Issue> related = new ArrayList<>(hierarchy.ancestors());
		related.addAll(hierarchy.children());
		for (Issue h : related) {
			if (h.getAssigneeIds() != null) ids.addAll(h.getAssigneeIds());
			ids.add(h.getReporterId());
		}
		ids.remove(null);
		if (ids.isEmpty()) return List.of();
		List<User> active = new ArrayList<>();
		for (User u : userRepo.findAllById(ids)) {
			if (u.isActive()) active.add(u);
		}
		if (participantOnly) {
			// Who else reaches the issue is the project's business, not the participant's.
			return active.stream().map(u -> DetailUser.of(u, true)).toList();
		}
		Set<String> canSee = reach.whoCanSee(issue, active.stream().map(User::getId).toList());
		return active.stream().map(u -> DetailUser.of(u, canSee.contains(u.getId()))).toList();
	}

	/** Permanently deletes a label from a project: removes it from the project's
	 * vocabulary and pulls it from every issue in the project that carries it. */
	public void removeProjectLabel(String projectId, String label, User user) {
		Project project = projects.get(projectId);
		if (user != null) projects.assertMember(project, user);
		if (project.getLabels() != null
				&& project.getLabels().removeIf(l -> l.getName().equals(label))) {
			projects.save(project);
		}
		Query tagged = new Query(Criteria.where("projectId").is(projectId).and("tags").is(label));
		tagged.fields().include("_id");
		List<Object> ids = mongo.find(tagged, org.bson.Document.class, mongo.getCollectionName(Issue.class)).stream()
				.map(issue -> issue.get("_id")).toList();
		mongo.updateMulti(
				new Query(Criteria.where("projectId").is(projectId).and("tags").is(label)),
				new Update().pull("tags", label),
				Issue.class);
		// The label leaves the search text of every issue it was pulled from.
		IssueSearchText.refresh(mongo, Criteria.where("_id").in(ids));
	}

	/**
	 * Adds any new issue tags to the project's reusable label vocabulary so they can be suggested when
	 * tagging other issues in the same project, up to {@link Project#MAX_LABELS} labels: past that a tag
	 * stays on its issue and no longer joins the vocabulary. Each new label is pushed onto the project on
	 * its own, and only while the project lacks a label of that name and has room, so a busy project
	 * neither rewrites its whole document for a label nor loses one that another save added meanwhile.
	 * Public because a cross-project move carries an issue's tags into the target project's vocabulary
	 * too (see {@link IssueMoveService}).
	 */
	public void mergeProjectLabels(Project project, List<String> tags) {
		if (tags == null || tags.isEmpty()) return;
		if (project.getLabels() == null) project.setLabels(new ArrayList<>());
		List<Project.Label> labels = project.getLabels();
		Set<String> existing = new HashSet<>(project.labelNames());
		for (String tag : tags) {
			if (tag == null || tag.isBlank() || !existing.add(tag) || labels.size() >= Project.MAX_LABELS) continue;
			Project.Label label = Project.Label.builder()
					.id(Project.newId())
					.name(tag)
					.hue(Project.labelHueAt(labels.size()))
					.build();
			Query room = Query.query(Criteria.where("_id").is(project.getId()).and("labels.name").ne(tag)
					.and("labels." + (Project.MAX_LABELS - 1)).exists(false));
			mongo.updateFirst(room, new Update().push("labels", label), Project.class);
			labels.add(label);
		}
	}

	public Page<IssueActivity> activityOf(String issueId, int page, int size, User user) {
		Issue issue = getForUser(issueId, user);
		if (reach.isParticipantOnly(issue, user)) {
			return participantHistory(issue.getId(), page, size, user.getId());
		}
		return activityOf(issue.getId(), page, size);
	}

	/**
	 * Whether somebody the issue is only shared with reads {@code entry}: not the project's
	 * sprint planning, and of the shares only their own. The rule {@link #participantHistory}
	 * asks the database.
	 */
	public static boolean participantMayRead(IssueActivity entry, String userId) {
		if (entry.getField() == IssueActivity.Field.SPRINT) return false;
		if (entry.getField() == IssueActivity.Field.PARTICIPANT_ADDED
				|| entry.getField() == IssueActivity.Field.PARTICIPANT_REMOVED) {
			return userId.equals(entry.getToValue()) || userId.equals(entry.getFromValue());
		}
		return true;
	}

	/** A page of an issue's history as a participant reads it; see {@link #participantMayRead}. */
	private Page<IssueActivity> participantHistory(String id, int page, int size, String userId) {
		Criteria otherShares = new Criteria().andOperator(
				Criteria.where("field").in(IssueActivity.Field.PARTICIPANT_ADDED, IssueActivity.Field.PARTICIPANT_REMOVED),
				Criteria.where("toValue").ne(userId),
				Criteria.where("fromValue").ne(userId));
		Query query = Query.query(Criteria.where("issueId").is(id)
				.norOperator(Criteria.where("field").is(IssueActivity.Field.SPRINT), otherShares));
		Pageable pageable = PageRequest.of(page, Math.min(size, 100), Sort.by(Sort.Direction.DESC, "createdAt"));
		long total = mongo.count(query, IssueActivity.class);
		return new org.springframework.data.domain.PageImpl<>(
				mongo.find(query.with(pageable), IssueActivity.class), pageable, total);
	}

	/** A page of the history of an issue whose access is settled. */
	private Page<IssueActivity> activityOf(String id, int page, int size) {
		return activities.findByIssueIdOrderByCreatedAtDesc(id,
				PageRequest.of(page, Math.min(size, 100)));
	}

	// ── change history ────────────────────────────────────────────────────

	/** A shallow copy of the fields we track for the change history. */
	private Issue snapshot(Issue issue) {
		return Issue.builder()
				// An update never re-homes an issue — IssueMoveService does, and reports
				// it itself. The watcher diff still compares it as a backstop, and a
				// field the diff reads but the snapshot drops reads as "null → current"
				// on *every* save: leaving this out announced a phantom project change
				// to every watcher of every edited issue.
				.projectId(issue.getProjectId())
				.title(issue.getTitle())
				.description(issue.getDescription())
				// The notification layer diffs the *document* to find newly added
				// mentions, and the change history diffs it to notice a formatting-only
				// edit. Leaving it out of the snapshot makes "before" always null, so
				// every mention reads as new and every unrelated edit re-notifies
				// everyone the description names.
				.descriptionDoc(issue.getDescriptionDoc())
				.type(issue.getType())
				.priority(issue.getPriority())
				.state(issue.getState())
				.assigneeId(issue.getAssigneeId())
				.assigneeIds(new ArrayList<>(issue.getAssigneeIds() != null ? issue.getAssigneeIds() : List.of()))
				.parentId(issue.getParentId())
				.sprintId(issue.getSprintId())
				.startDate(issue.getStartDate())
				.dueDate(issue.getDueDate())
				.estimateMinutes(issue.getEstimateMinutes())
				.storyPoints(issue.getStoryPoints())
				.tags(new ArrayList<>(issue.getTags() != null ? issue.getTags() : List.of()))
				// Not shown in the change history, but the watcher diff reads them:
				// a re-scheduled dependency and an archival are both changes someone
				// subscribed to the issue asked to hear about.
				.dependsOnIds(new ArrayList<>(
						issue.getDependsOnIds() != null ? issue.getDependsOnIds() : List.of()))
				.archived(issue.isArchived())
				.build();
	}

	/** Diffs tracked fields and persists one activity entry per change. */
	private void recordChanges(Issue before, Issue after, User editor) {
		String actor = editor != null ? editor.getId() : null;
		List<IssueActivity> log = new ArrayList<>();
		add(log, after.getId(), actor, IssueActivity.Field.TITLE,
				before.getTitle(), after.getTitle());
		// Description bodies can be large; record that it changed, not the text.
		// Diffed on the document rather than its plain-text projection: bolding a
		// word or adding a table changes the description without changing a single
		// character of the derived text.
		if (!Objects.equals(before.getDescriptionDoc(), after.getDescriptionDoc())) {
			log.add(entry(after.getId(), actor, IssueActivity.Field.DESCRIPTION, null, null));
		}
		add(log, after.getId(), actor, IssueActivity.Field.TYPE,
				name(before.getType()), name(after.getType()));
		add(log, after.getId(), actor, IssueActivity.Field.PRIORITY,
				name(before.getPriority()), name(after.getPriority()));
		add(log, after.getId(), actor, IssueActivity.Field.STATE,
				before.getState(), after.getState());
		add(log, after.getId(), actor, IssueActivity.Field.ASSIGNEE,
				before.getAssigneeId(), after.getAssigneeId());
		add(log, after.getId(), actor, IssueActivity.Field.SPRINT,
				before.getSprintId(), after.getSprintId());
		add(log, after.getId(), actor, IssueActivity.Field.PARENT,
				before.getParentId(), after.getParentId());
		add(log, after.getId(), actor, IssueActivity.Field.START_DATE,
				str(before.getStartDate()), str(after.getStartDate()));
		add(log, after.getId(), actor, IssueActivity.Field.DUE_DATE,
				str(before.getDueDate()), str(after.getDueDate()));
		add(log, after.getId(), actor, IssueActivity.Field.ESTIMATE,
				str(before.getEstimateMinutes()), str(after.getEstimateMinutes()));
		add(log, after.getId(), actor, IssueActivity.Field.STORY_POINTS,
				str(before.getStoryPoints()), str(after.getStoryPoints()));
		List<String> beforeTags = before.getTags() != null ? before.getTags() : List.of();
		List<String> afterTags = after.getTags() != null ? after.getTags() : List.of();
		if (!beforeTags.equals(afterTags)) {
			log.add(entry(after.getId(), actor, IssueActivity.Field.TAGS,
					String.join(", ", beforeTags), String.join(", ", afterTags)));
		}
		if (!log.isEmpty()) activities.saveAll(log);
	}

	private void add(List<IssueActivity> log, String issueId, String actor,
			IssueActivity.Field field, String from, String to) {
		if (Objects.equals(from, to)) return;
		log.add(entry(issueId, actor, field, from, to));
	}

	private IssueActivity entry(String issueId, String actor,
			IssueActivity.Field field, String from, String to) {
		return IssueActivity.builder()
				.issueId(issueId)
				.actorId(actor)
				.field(field)
				.fromValue(from)
				.toValue(to)
				.build();
	}

	private String name(Enum<?> value) {
		return value != null ? value.name() : null;
	}

	private String str(Object value) {
		return value != null ? value.toString() : null;
	}

	/** Filtered, paginated search. Free-text is regex-escaped (NoSQL injection safe). */
	public Page<Issue> search(String projectId, String state, String assigneeId, String sprintId,
			String type, String text, boolean noSprint, int page, int size, User user) {
		return search(projectId, state, assigneeId, sprintId, type, text, noSprint, false, null,
				page, size, user);
	}

	public Page<Issue> search(String projectId, String state, String assigneeId, String sprintId,
			String type, String text, boolean noSprint, boolean archived, int page, int size,
			User user) {
		return search(projectId, state, assigneeId, sprintId, type, text, noSprint, archived, null,
				page, size, user);
	}

	/** How long the aggregation behind one page in a computed order may take. */
	static final java.time.Duration SORTED_PAGE_TIME = java.time.Duration.ofSeconds(5);

	/** The deepest page the list serves; scrolling that far is a search waiting to happen. */
	static final int PAGE_INDEX_MAX = 10_000;

	/**
	 * One page of issues in a computed order (HP-66), see {@link IssueListSort}. The aggregation
	 * sorts only what the order needs and returns the page's ids; the issues are read by id and put
	 * back in that order. A stable {@code _id} tiebreaker keeps pages from repeating or dropping a
	 * row when keys tie.
	 *
	 * @throws ApiException 503 when the database gives up on the order within {@link #SORTED_PAGE_TIME}
	 */
	private List<Issue> sortedPage(Criteria where, IssueListSort.Order order, Pageable pageable,
			List<Project> readable) {
		List<AggregationOperation> stages = new ArrayList<>();
		stages.add(Aggregation.match(where));
		stages.addAll(IssueListSort.stages(order, new IssueListSort.Context(
				Map.of("users", mongo.getCollectionName(User.class),
						"projects", mongo.getCollectionName(Project.class),
						"sprints", mongo.getCollectionName(Sprint.class)),
				readable.stream().map(Project::getId).toList(),
				workflowOrder(readable))));
		stages.add(Aggregation.skip(pageable.getOffset()));
		stages.add(Aggregation.limit(pageable.getPageSize()));
		stages.add(IssueListSort.idsOnly());
		var aggregation = Aggregation.newAggregation(Issue.class, stages)
				.withOptions(AggregationOptions.builder().allowDiskUse(true).maxTime(SORTED_PAGE_TIME).build());
		List<String> ids;
		try {
			ids = mongo.aggregate(aggregation, Issue.class, org.bson.Document.class).getMappedResults().stream()
					.map(row -> String.valueOf(row.get("_id"))).toList();
		}
		catch (RuntimeException ex) {
			for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
				if (cause instanceof com.mongodb.MongoExecutionTimeoutException) {
					throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "error.issues.busy");
				}
			}
			throw ex;
		}
		if (ids.isEmpty()) return List.of();
		Map<String, Issue> byId = new HashMap<>();
		for (Issue issue : mongo.find(Query.query(Criteria.where("_id").in(ids)), Issue.class)) {
			byId.put(issue.getId(), issue);
		}
		return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
	}

	/** The workflow states of [projects], upper case, each where the first project lists it. */
	static List<String> workflowOrder(List<Project> projects) {
		java.util.LinkedHashSet<String> states = new java.util.LinkedHashSet<>();
		for (Project project : projects) {
			for (String name : project.workflowStateNames()) {
				if (name != null) states.add(name.toUpperCase(java.util.Locale.ROOT));
			}
		}
		return List.copyOf(states);
	}

	/**
	 * Multi-select + range facets for the issue list, so a filtered page comes
	 * back already reduced by the server (instead of the client draining every
	 * page and filtering in Dart). All list fields may be null/empty and every
	 * single-value field stays supported for backward compatibility.
	 */
	public record SearchParams(String projectId, String state, List<String> states,
			String assigneeId, List<String> assigneeIds, String sprintId,
			String type, List<String> types, List<String> priorities, String text,
			boolean noSprint, boolean archived, java.time.LocalDate createdFrom,
			java.time.LocalDate createdTo, java.time.LocalDate dueFrom, java.time.LocalDate dueTo,
			String sort, int page, int size) {
	}

	/** Backward-compatible single-value search (MCP / legacy callers). */
	public Page<Issue> search(String projectId, String state, String assigneeId, String sprintId,
			String type, String text, boolean noSprint, boolean archived, String sort, int page,
			int size, User user) {
		return search(new SearchParams(projectId, state, null, assigneeId, null, sprintId, type,
				null, null, text, noSprint, archived, null, null, null, null, sort, page, size), user);
	}

	public Page<Issue> search(SearchParams p, User user) {
		// Every condition goes into one $and: several of them are $or groups, and a query holds
		// only one top-level $or.
		List<Criteria> filters = new ArrayList<>();
		// Archived issues are soft-deleted: hidden everywhere by default, listed
		// only when explicitly requested (the "Archived" view). `ne(true)` keeps
		// matching pre-migration documents that lack the flag.
		filters.add(p.archived()
				? Criteria.where("archived").is(true)
				: Criteria.where("archived").ne(true));
		// Everyone is limited to active (non-archived) projects — an archived
		// project is deactivated, so its issues never surface anywhere — and to the
		// projects the reader belongs to (A01). visibleTo already excludes archived
		// projects, so it is exactly that scope.
		List<Project> visible = projects.visibleTo(user);
		List<String> scope = visible.stream().map(Project::getId).toList();
		IssueListSort.Order order = IssueListSort.parse(p.sort());
		Pageable pageable = PageRequest.of(Math.clamp(p.page(), 0, PAGE_INDEX_MAX), Math.min(p.size(), 100),
				order.indexed() ? IssueListSort.indexedSort(order) : Sort.unsorted());
		if (p.projectId() != null && !scope.contains(p.projectId())) {
			return Page.empty(pageable);
		}
		// State: multi-select wins over the single legacy param. Workflow-state
		// names are free-form, mixed-case strings ("In Progress"); the client sends
		// UPPER-CASE facet codes ("IN PROGRESS"), so the multi-select match is
		// anchored + case-insensitive (regex, term quoted so it is injection-safe).
		if (nonEmpty(p.states())) {
			filters.add(new Criteria().orOperator(p.states().stream()
					.map(s -> Criteria.where("state").regex("^" + Pattern.quote(s) + "$", "i"))
					.toArray(Criteria[]::new)));
		}
		else if (p.state() != null) filters.add(Criteria.where("state").is(p.state()));
		// Assignee: membership in the list (primary + secondary), legacy field too.
		if (nonEmpty(p.assigneeIds())) {
			filters.add(new Criteria().orOperator(
					Criteria.where("assigneeIds").in(p.assigneeIds()),
					Criteria.where("assigneeId").in(p.assigneeIds())));
		}
		else if (p.assigneeId() != null) {
			filters.add(new Criteria().orOperator(
					Criteria.where("assigneeIds").is(p.assigneeId()),
					Criteria.where("assigneeId").is(p.assigneeId())));
		}
		if (p.sprintId() != null) filters.add(Criteria.where("sprintId").is(p.sprintId()));
		else if (p.noSprint()) filters.add(Criteria.where("sprintId").is(null));
		if (nonEmpty(p.types())) filters.add(Criteria.where("type").in(p.types()));
		else if (p.type() != null) filters.add(Criteria.where("type").is(p.type()));
		if (nonEmpty(p.priorities())) filters.add(Criteria.where("priority").in(p.priorities()));
		if (p.dueFrom() != null || p.dueTo() != null) {
			Criteria due = Criteria.where("dueDate");
			if (p.dueFrom() != null) due = due.gte(p.dueFrom());
			if (p.dueTo() != null) due = due.lte(p.dueTo());
			filters.add(due);
		}
		if (p.createdFrom() != null || p.createdTo() != null) {
			Criteria created = Criteria.where("createdAt");
			if (p.createdFrom() != null) {
				created = created.gte(p.createdFrom().atStartOfDay(java.time.ZoneOffset.UTC).toInstant());
			}
			if (p.createdTo() != null) {
				// Inclusive of the whole 'to' day → exclusive start of the next day.
				created = created.lt(p.createdTo().plusDays(1)
						.atStartOfDay(java.time.ZoneOffset.UTC).toInstant());
			}
			filters.add(created);
		}
		if (p.text() != null && !p.text().isBlank()) {
			String quoted = Pattern.quote(p.text().trim());
			filters.add(new Criteria().orOperator(
					Criteria.where("title").regex(quoted, "i"),
					Criteria.where("readableId").regex("^" + quoted, "i")));
		}
		Criteria where = p.projectId() != null
				? new Criteria().andOperator(and(filters, Criteria.where("projectId").is(p.projectId())))
				: inScope(filters, scope, user);
		Query query = Query.query(where);
		long total = mongo.count(query, Issue.class);
		List<Issue> found = order.indexed()
				? mongo.find(query.with(pageable), Issue.class)
				: sortedPage(where, order, pageable, visible);
		List<Issue> content = viewedFrom(found, scope, user);
		return new org.springframework.data.domain.PageImpl<>(content, pageable, total);
	}

	/**
	 * {@code issue} as somebody it is only shared with may read it (HIN-136): none of the
	 * project's people (other watchers, the other participants), sprint or dependencies. A copy; the
	 * stored issue is untouched.
	 */
	public static Issue participantView(Issue issue, String userId) {
		boolean watching = issue.getWatcherIds() != null && issue.getWatcherIds().contains(userId);
		return issue.toBuilder()
				// Their own subscription stays: the app shows from it whether they watch.
				.watcherIds(watching ? new ArrayList<>(List.of(userId)) : new ArrayList<>())
				.participantIds(new ArrayList<>(List.of(userId)))
				.participantMeta(new ArrayList<>())
				.sprintId(null)
				.dependsOnIds(new ArrayList<>())
				.build();
	}

	/** {@code issue} as {@code user} may read it; see {@link #participantView} and {@link #withImageTrust}. */
	public Issue viewFor(Issue issue, User user) {
		Issue view = reach.isParticipantOnly(issue, user) ? participantView(issue, user.getId()) : issue;
		return withImageTrust(view, user);
	}

	/**
	 * [issue] marked with whether [user] loads its external images without being asked
	 * (HIN-181): they trust the domain of the mail it came from, or a parent domain of it.
	 */
	public static Issue withImageTrust(Issue issue, User user) {
		String sender = issue.externalImageSender();
		boolean trusted = sender != null && user != null && com.ahmadre.hinata.user.SenderDomains.covers(
				user.getTrustedImageSenders().stream().map(com.ahmadre.hinata.user.TrustedImageSender::domain).toList(),
				sender);
		issue.setImagesTrustedByViewer(trusted);
		return issue;
	}

	/**
	 * A list as {@code user} reads it: the issues outside the projects they reach
	 * ({@code visibleProjectIds}) are only shared with them and go out as {@link #participantView}.
	 */
	public static List<Issue> viewedFrom(List<Issue> found, Collection<String> visibleProjectIds, User user) {
		return found.stream().map(issue -> visibleProjectIds.contains(issue.getProjectId()) ? issue
				: participantView(issue, user.getId())).toList();
	}

	/**
	 * {@code filters} over the issues {@code user} may list: those in the projects they reach
	 * ({@code visibleProjectIds}, from {@link ProjectService#visibleTo}) and those shared with
	 * them (HIN-136).
	 *
	 * <p>A top-level {@code $or} whose branches each carry every filter, rather than one
	 * {@code $or} inside the filters: so the planner plans each branch on its own index
	 * ({@code proj_arch_updated}, {@code participants_updated}) instead of settling on a scan
	 * of every unarchived issue followed by a sort of whole documents.
	 */
	private static Criteria inScope(List<Criteria> filters, List<String> visibleProjectIds, User user) {
		Criteria shared = new Criteria().andOperator(and(filters, Criteria.where("participantIds").is(user.getId())));
		if (visibleProjectIds.isEmpty()) return shared;
		return new Criteria().orOperator(
				new Criteria().andOperator(and(filters, Criteria.where("projectId").in(visibleProjectIds))),
				shared);
	}

	private static List<Criteria> and(List<Criteria> filters, Criteria one) {
		List<Criteria> all = new ArrayList<>(filters);
		all.add(one);
		return all;
	}

	private static boolean nonEmpty(List<String> list) {
		return list != null && !list.isEmpty();
	}

	/**
	 * Minimal issue summary for the @-mention menu dropdown rows: just enough to
	 * render a row (readable id, title) and pick the type glyph ([type]).
	 */
	public record IssueRef(String id, String readableId, String title, String type) {
	}

	/** Cap on mention-search / batch-resolve results (bounds the query + payload). */
	private static final int MENTION_LIMIT = 20;

	/**
	 * Type-ahead for the comment @-mention menu — a small capped list, ACL-scoped,
	 * so the client never drains the whole project issue set to power the menu.
	 */
	public List<IssueRef> mentionSearch(String projectId, String q, User user) {
		Page<Issue> page = search(new SearchParams(projectId, null, null, null, null, null, null,
				null, null, q, false, false, null, null, null, null, null, 0, MENTION_LIMIT), user);
		return page.getContent().stream()
				.map(i -> new IssueRef(i.getId(), i.getReadableId(), i.getTitle(),
						i.getType() != null ? i.getType().name() : null))
				.toList();
	}

	/**
	 * Resolves readable ids (e.g. {@code HIN-1}) to the full issues for
	 * {@code {{issue:KEY}}} chip + hover-card rendering (which needs state,
	 * assignee, priority and labels). Scoped to the caller's visible projects and
	 * capped, so the client resolves only the keys actually referenced instead of
	 * draining the whole project issue set.
	 */
	public List<Issue> resolveIssues(List<String> keys, User user) {
		if (keys == null || keys.isEmpty()) {
			return List.of();
		}
		List<String> capped = keys.stream().distinct().limit(MENTION_LIMIT).toList();
		List<String> scope = projects.visibleTo(user).stream().map(Project::getId).toList();
		// Match the ids an issue carries *now* or carried before it was moved to
		// another project, so a {{issue:…}} chip written under the old key keeps
		// resolving — the same redirect the single-issue lookup performs. Without
		// this a moved issue would still open via /browse/<old key> but render as
		// a broken chip everywhere it was referenced.
		List<String> normalized = capped.stream()
				.map(key -> key.toUpperCase(java.util.Locale.ROOT))
				.toList();
		// The issues shared with the caller resolve too, so a chip in their own comment works.
		Query query = Query.query(inScope(List.of(new Criteria().orOperator(
				Criteria.where("readableId").in(capped),
				Criteria.where("formerReadableIds").in(normalized))), scope, user));
		return viewedFrom(mongo.find(query, Issue.class), scope, user);
	}

	/**
	 * Names a batch of issues by their ids — the key and the title, nothing else — for a form
	 * that holds only ids and has to label them (a time entry being edited). Capped like
	 * {@link #resolveIssues}; an id the caller cannot see is simply absent.
	 *
	 * <p>Reads the named issues first and decides visibility on them: once per distinct
	 * project, or by the issue's participant list for one shared with the caller. Listing
	 * every project the caller may see would cost more than the handful of ids asked about.
	 */
	public List<IssueRef> refs(List<String> ids, User user) {
		if (ids == null || ids.isEmpty()) {
			return List.of();
		}
		List<String> capped = ids.stream().filter(java.util.Objects::nonNull).distinct()
				.limit(MENTION_LIMIT).toList();
		Query query = Query.query(Criteria.where("_id").in(capped));
		query.fields().include("readableId", "title", "type", "projectId", "participantIds");
		// Plain documents: Issue has primitive fields, and a projection that leaves them out
		// cannot be turned back into one.
		List<org.bson.Document> found = mongo.find(query, org.bson.Document.class, "issues");
		Map<String, Boolean> projectVisible = new HashMap<>();
		return found.stream()
				.filter(doc -> {
					Object participants = doc.get("participantIds");
					if (participants instanceof Collection<?> list && list.contains(user.getId())) {
						return true;
					}
					String projectId = doc.getString("projectId");
					// The project rule of IssueReach, asked once per project.
					return projectId != null && projectVisible.computeIfAbsent(projectId,
							id -> reach.canSee(Issue.builder().projectId(id).build(), user));
				})
				.map(doc -> new IssueRef(String.valueOf(doc.get("_id")), doc.getString("readableId"),
						doc.getString("title"), doc.get("type") == null ? null : String.valueOf(doc.get("type"))))
				.toList();
	}

	public IssueComment addComment(String issueId, RichText content, User author) {
		return addComment(issueId, content, null, author);
	}

	/**
	 * Posts a text comment, optionally as a reply that quotes {@code replyToId}
	 * (WhatsApp-style). A dangling/foreign reply target is silently ignored so the
	 * comment is still posted.
	 *
	 * <p>Takes a {@link RichText} rather than a string so that every caller — the
	 * app, MCP, a smart commit, an e-mail reply — has already gone through
	 * {@link RichTextService} and the stored plain text is guaranteed to match the
	 * stored document.
	 */
	public IssueComment addComment(String issueId, RichText content, String replyToId, User author) {
		return addComment(issueId, content, replyToId, author, null);
	}

	/**
	 * As above, for content that did not come from its author's own hand: a smart commit stands
	 * under whoever connected the repository ({@link ContentOrigin#GIT}), which moderation must not
	 * mistake for that person writing it (HIN-169). Null is a member writing.
	 */
	public IssueComment addComment(String issueId, RichText content, String replyToId, User author,
			ContentOrigin origin) {
		Issue issue = get(issueId);
		assertAccess(issue, author);
		TextVerdict text = textCheck.require(content.text(), TextField.COMMENT, null);
		IssueComment.IssueCommentBuilder builder = IssueComment.builder()
				.issueId(issue.getId())
				.authorId(author.getId())
				.origin(origin)
				.text(content.text())
				.textDoc(content.doc());
		applyReplyTo(builder, issue.getId(), replyToId);
		IssueComment saved = comments.save(builder.build());
		textCheck.afterSave(new ContentRef(ContentKind.COMMENT, saved.getId(), issue.getId(), issue.getProjectId()),
				TextField.COMMENT, text);
		// Notifications are best-effort: a failure in the mail/push fan-out (e.g.
		// an SMTP hiccup, or a body the mail layer can't encode) must NEVER undo
		// the already-saved comment by bubbling a 500 back to the author.
		try {
			notifications.notifyComment(issue, author, saved);
		}
		catch (RuntimeException ex) {
			LOGGER.warn("comment notification failed for issue {} (comment kept)",
					issue.getId(), ex);
		}
		commentEvents.publishChanged(issue.getId());
		return saved;
	}

	/**
	 * Attaches the reply target to the builder, normalising to the thread ROOT:
	 * flat one-level threading means a reply to a reply shares the same
	 * {@code replyToId} (the root), so a thread stays a single flat list. The
	 * denormalised quote snapshot still records the DIRECT target. A dangling or
	 * foreign target is silently ignored (the comment posts as top-level).
	 */
	private void applyReplyTo(IssueComment.IssueCommentBuilder builder, String issueId,
			String replyToId) {
		if (replyToId == null || replyToId.isBlank()) {
			return;
		}
		IssueComment target = comments.findById(replyToId)
				.filter(c -> c.getIssueId().equals(issueId))
				.orElse(null);
		if (target == null) {
			return;
		}
		String rootId = (target.getReplyToId() != null && !target.getReplyToId().isBlank())
				? target.getReplyToId()
				: target.getId();
		builder.replyToId(rootId)
				.replyToTargetId(target.getId())
				.replyToAuthorId(target.getAuthorId())
				.replyToPreview(previewOf(target));
	}

	/** Compact one-line quote preview ("🎤" for voice) for a reply snapshot. */
	static String previewOf(IssueComment comment) {
		if (comment.resolvedType() == IssueComment.Type.VOICE) {
			return "🎤";
		}
		return previewOf(comment.getText());
	}

	/** The quote preview of a text comment's plain [text]; how a scrub finds the quotes it left. */
	static String previewOf(String plainText) {
		String text = plainText == null ? "" : plainText.strip();
		text = text.replaceAll("\\s+", " ");
		return text.length() > 140 ? text.substring(0, 140) + "…" : text;
	}

	public Page<IssueComment> commentsOf(String issueId, int page, int size, User user) {
		return commentsOf(issueId, page, size, "newest", user);
	}

	/**
	 * One page of a thread's TOP-LEVEL comments (replies excluded), ordered by
	 * {@code sort} ("oldest" → oldest-first, else newest-first). Each comment's
	 * transient {@code replyCount} is populated in one batched aggregation.
	 */
	public Page<IssueComment> commentsOf(String issueId, int page, int size, String sort,
			User user) {
		return commentsOf(getForUser(issueId, user).getId(), page, size, sort);
	}

	/** A page of top-level comments of an issue whose access is settled. */
	private Page<IssueComment> commentsOf(String id, int page, int size, String sort) {
		Sort.Direction dir = "oldest".equalsIgnoreCase(sort)
				? Sort.Direction.ASC
				: Sort.Direction.DESC;
		Page<IssueComment> result = comments.findByIssueIdAndReplyToIdIsNull(id,
				PageRequest.of(page, Math.min(size, 100), Sort.by(dir, "createdAt")));
		attachReplyCounts(result.getContent());
		return result;
	}

	/** One page of a root comment's replies, oldest-first (flat, one level). */
	public Page<IssueComment> repliesOf(String issueId, String rootId, int page, int size,
			User user) {
		IssueComment root = requireComment(issueId, rootId, user);
		return comments.findByReplyToId(root.getId(),
				PageRequest.of(page, Math.min(size, 100),
						Sort.by(Sort.Direction.ASC, "createdAt")));
	}

	/** Populates the transient {@code replyCount} on a page of top-level comments. */
	private void attachReplyCounts(List<IssueComment> roots) {
		if (roots.isEmpty()) {
			return;
		}
		List<String> ids = roots.stream().map(IssueComment::getId).toList();
		Map<String, Long> counts = new HashMap<>();
		// Never let a count hiccup break the comment list — default to 0 instead.
		try {
			for (IssueCommentRepository.ReplyCount rc : comments.countRepliesGrouped(ids)) {
				counts.put(rc.rootId(), rc.count());
			}
		}
		catch (RuntimeException ex) {
			LOGGER.warn("reply-count aggregation failed (counts default to 0)", ex);
		}
		for (IssueComment c : roots) {
			c.setReplyCount(counts.getOrDefault(c.getId(), 0L).intValue());
		}
	}

	/**
	 * Stores a recorded voice message as a {@link IssueComment.Type#VOICE}
	 * comment: the audio blob goes to object storage under {@code voice/}, while
	 * the pre-computed waveform peaks + duration are persisted inline so the feed
	 * renders the bubble without re-decoding the audio.
	 */
	public IssueComment addVoiceComment(String issueId, MultipartFile file, int durationMs,
			List<Integer> peaks, User author) {
		return addVoiceComment(issueId, file, durationMs, peaks, null, author);
	}

	public IssueComment addVoiceComment(String issueId, MultipartFile file, int durationMs,
			List<Integer> peaks, String replyToId, User author) {
		Issue issue = get(issueId);
		assertAccess(issue, author);
		// Clamp untrusted metadata: non-negative duration, at most VOICE_MAX_PEAKS
		// bars, each normalised into 0–100.
		int safeDuration = Math.max(0, durationMs);
		List<Integer> safePeaks = new ArrayList<>();
		if (peaks != null) {
			peaks.stream()
					.filter(Objects::nonNull)
					.limit(VOICE_MAX_PEAKS)
					.forEach(p -> safePeaks.add(Math.clamp(p, 0, 100)));
		}
		// Types, size and the audio's signature are the gate's (per recording platform).
		StorageService.Stored stored = storage.putUserObject(StorageService.newObjectKey(VOICE_PREFIX),
				UploadCandidate.of(UploadKind.VOICE, file));
		IssueComment.Voice voice = IssueComment.Voice.builder()
				.objectKey(stored.objectKey())
				.durationMs(safeDuration)
				.peaks(safePeaks)
				.size(stored.size())
				.contentType(stored.contentType())
				.build();
		IssueComment.IssueCommentBuilder builder = IssueComment.builder()
				.issueId(issue.getId())
				.authorId(author.getId())
				.type(IssueComment.Type.VOICE)
				.voice(voice);
		applyReplyTo(builder, issue.getId(), replyToId);
		IssueComment saved = comments.save(builder.build());
		// A voice comment has no document → notifyComment falls back to a
		// "commented on <title>" body. Best-effort (see addComment): never fail a
		// saved voice comment on it.
		try {
			notifications.notifyComment(issue, author, saved);
		}
		catch (RuntimeException ex) {
			LOGGER.warn("voice-comment notification failed for issue {} (comment kept)",
					issue.getId(), ex);
		}
		commentEvents.publishChanged(issue.getId());
		return saved;
	}

	/** Authorised read of a voice comment's audio bytes for the bytes proxy. */
	public StorageService.StoredObject loadVoice(String issueId, String commentId, User user) {
		IssueComment comment = requireComment(issueId, commentId, user);
		if (comment.resolvedType() != IssueComment.Type.VOICE || comment.getVoice() == null) {
			throw ApiException.notFound("comment");
		}
		return storage.getObject(comment.getVoice().getObjectKey())
				.orElseThrow(() -> ApiException.notFound("voice"));
	}

	/** Edit a comment's text. Only the comment's own author may edit it. */
	public IssueComment editComment(String issueId, String commentId, RichText content, User editor) {
		return editComment(issueId, commentId, stored -> content, editor);
	}

	/**
	 * As above, but the replacement content is resolved <em>against the comment as
	 * it is stored</em>. That is what lets a caller decide "this legacy,
	 * markdown-only edit carries no actual change" and return {@code null}, which
	 * leaves the stored document untouched instead of replacing it with a
	 * flattening of itself.
	 */
	public IssueComment editComment(String issueId, String commentId,
			java.util.function.Function<IssueComment, RichText> resolver, User editor) {
		OnIssue found = requireCommentOn(issueId, commentId, editor);
		IssueComment comment = found.comment();
		if (!comment.getAuthorId().equals(editor.getId())) {
			throw ApiException.forbidden("error.comment.editOwnOnly");
		}
		if (comment.resolvedType() == IssueComment.Type.VOICE) {
			throw ApiException.badRequest("error.comment.voiceNotEditable");
		}
		// Moderation removed it: it may be deleted, never written again (HIN-169).
		if (CommentContentSurface.isRemoved(comment)) {
			throw ApiException.conflict("error.moderation.removedNotWritable");
		}
		RichText content = resolver.apply(comment);
		if (content == null) return withReplyCount(comment);
		TextVerdict text = textCheck.require(
				TextCheck.Entry.ifChanged(TextField.COMMENT, content.text(), comment.getText())).of(TextField.COMMENT);
		// Atomic field $set (not a whole-document save) so a concurrent
		// reaction/pin on the same comment isn't clobbered by a stale edit copy.
		// The document and its derived text are set together — they must never be
		// observable out of step.
		Instant editedAt = Instant.now();
		IssueComment saved = mongo.findAndModify(
				Query.query(Criteria.where("_id").is(commentId).and("authorId").is(editor.getId())
						.and(CommentContentSurface.MARK_STATE).ne(MarkState.REMOVED.name())),
				new Update().set("text", content.text()).set("textDoc", content.doc())
						.set("editedAt", editedAt),
				org.springframework.data.mongodb.core.FindAndModifyOptions.options().returnNew(true),
				IssueComment.class);
		if (saved == null) {
			saved = comment;
		}
		else if (text.opensCase()) {
			textCheck.afterSave(new ContentRef(ContentKind.COMMENT, saved.getId(), saved.getIssueId(),
					found.issue().getProjectId()), TextField.COMMENT, text);
		}
		commentEvents.publishChanged(comment.getIssueId());
		return withReplyCount(saved);
	}

	/**
	 * Delete a comment. The author may delete their own; the people who run the
	 * project (its leads and the Team-Admins of a team owning it) may moderate any.
	 * Deleting a ROOT cascades its whole reply thread (and frees each reply's blob).
	 */
	public void deleteComment(String issueId, String commentId, User user) {
		OnIssue found = requireCommentOn(issueId, commentId, user);
		IssueComment comment = found.comment();
		Issue issue = found.issue();
		if (!comment.getAuthorId().equals(user.getId())
				&& !projects.canManage(projects.get(issue.getProjectId()), user)) {
			throw ApiException.forbidden("error.comment.deleteOwnOnly");
		}
		// Whatever quotes, the bell and the digests copied of it goes with it, the replies'
		// words included, in one scrub (HIN-169).
		DeletedContent.Request deletion = deleted.begin();
		deletion.copiesOf(DeletedContent.sourceOf(comment, issue));
		// A top-level comment owns a flat reply thread — remove it too so replies
		// don't orphan, freeing any voice blobs they hold (best-effort).
		if (comment.getReplyToId() == null) {
			for (IssueComment reply : comments.findByReplyToId(comment.getId())) {
				deletion.voiceOf(issue, reply);
				deletion.copiesOf(DeletedContent.sourceOf(reply, issue));
			}
			comments.deleteByReplyToId(comment.getId());
		}
		comments.delete(comment);
		// Free the audio blob backing a voice message (best-effort; delete() logs).
		deletion.voiceOf(issue, comment);
		deletion.finish();
		commentEvents.publishChanged(comment.getIssueId());
	}

	/**
	 * Toggles the caller's emoji reaction on a comment (WhatsApp-style: one per
	 * user — a new emoji replaces theirs, the same emoji removes it). Any project
	 * member may react.
	 */
	public IssueComment reactToComment(String issueId, String commentId, String emoji, User user) {
		IssueComment comment = requireComment(issueId, commentId, user);
		String normalized = emoji == null ? "" : emoji.strip();
		if (!ReactionEmoji.isSingle(normalized)) {
			throw ApiException.badRequest("error.issue.reactionNotEmoji");
		}
		// Toggle intent from the loaded snapshot: same emoji → remove.
		List<IssueComment.Reaction> reactions = comment.getReactions();
		IssueComment.Reaction mine = reactions == null ? null : reactions.stream()
				.filter(r -> user.getId().equals(r.getUserId()))
				.findFirst()
				.orElse(null);
		boolean sameEmoji = mine != null && normalized.equals(mine.getEmoji());
		// Atomic $pull-then-$push (each op is server-side atomic) instead of a
		// whole-document read-modify-write, so two users reacting concurrently on
		// the same comment can't lose each other's reaction (last-writer-wins).
		Query q = Query.query(Criteria.where("_id").is(commentId)
				.and("issueId").is(comment.getIssueId()));
		mongo.updateFirst(q,
				new Update().pull("reactions", new org.bson.Document("userId", user.getId())),
				IssueComment.class);
		if (!sameEmoji) {
			mongo.updateFirst(q,
					new Update().push("reactions", IssueComment.Reaction.builder()
							.emoji(normalized)
							.userId(user.getId())
							.createdAt(Instant.now())
							.build()),
					IssueComment.class);
		}
		IssueComment saved = comments.findById(commentId).orElse(comment);
		commentEvents.publishChanged(comment.getIssueId());
		return withReplyCount(saved);
	}

	/** Pins/unpins a comment. Any project member may pin and unpin; a participant may not. */
	public IssueComment setPinned(String issueId, String commentId, boolean pinned, User user) {
		Issue issue = get(issueId);
		// Pinning decides what every reader sees first, so it stays with the project.
		assertCanEdit(issue, user);
		IssueComment comment = commentOf(issue, commentId);
		// Atomic $set of just the pin fields, so pinning doesn't overwrite a
		// concurrent reaction/edit on the same comment.
		IssueComment saved = mongo.findAndModify(
				Query.query(Criteria.where("_id").is(commentId)),
				new Update().set("pinned", pinned).set("pinnedAt", pinned ? Instant.now() : null),
				org.springframework.data.mongodb.core.FindAndModifyOptions.options().returnNew(true),
				IssueComment.class);
		if (saved == null) {
			saved = comment;
		}
		commentEvents.publishChanged(comment.getIssueId());
		return withReplyCount(saved);
	}

	/** Pinned TOP-LEVEL comments of a thread, in pin order — surfaced above the feed. */
	public List<IssueComment> pinnedComments(String issueId, User user) {
		return pinnedComments(getForUser(issueId, user).getId());
	}

	/** The pinned comments of an issue whose access is settled. */
	private List<IssueComment> pinnedComments(String id) {
		List<IssueComment> pinned = comments.findByIssueIdAndPinnedIsTrueOrderByPinnedAtAsc(id)
				.stream()
				.filter(c -> c.getReplyToId() == null)
				.toList();
		attachReplyCounts(pinned);
		return pinned;
	}

	/** Sets the read-time reply count on a single comment (0 for a reply). */
	private IssueComment withReplyCount(IssueComment comment) {
		comment.setReplyCount((int) comments.countByReplyToId(comment.getId()));
		return comment;
	}

	private IssueComment requireComment(String issueId, String commentId, User user) {
		return requireCommentOn(issueId, commentId, user).comment();
	}

	/** A comment and the issue it is on, both read once. */
	private record OnIssue(Issue issue, IssueComment comment) {
	}

	private OnIssue requireCommentOn(String issueId, String commentId, User user) {
		Issue issue = get(issueId);
		assertAccess(issue, user);
		return new OnIssue(issue, commentOf(issue, commentId));
	}

	private IssueComment commentOf(Issue issue, String commentId) {
		return comments.findById(commentId)
				.filter(c -> c.getIssueId().equals(issue.getId()))
				.orElseThrow(() -> ApiException.notFound("comment"));
	}
}
