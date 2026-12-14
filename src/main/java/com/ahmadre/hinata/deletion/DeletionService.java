package com.ahmadre.hinata.deletion;

import com.ahmadre.hinata.article.Article;
import com.ahmadre.hinata.article.ArticleService;
import com.ahmadre.hinata.board.AgileBoard;
import com.ahmadre.hinata.board.AgileBoardRepository;
import com.ahmadre.hinata.board.Sprint;
import com.ahmadre.hinata.board.SprintRepository;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.issue.IssueSearchText;
import com.ahmadre.hinata.issue.IssueActivity;
import com.ahmadre.hinata.issue.IssueComment;
import com.ahmadre.hinata.issue.IssueRepository;
import com.ahmadre.hinata.me.ViewPreferenceService;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectAvatarService;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.project.ProjectService;
import com.ahmadre.hinata.storage.StorageService;
import com.ahmadre.hinata.team.ProjectAccess;
import com.ahmadre.hinata.team.Team;
import com.ahmadre.hinata.team.TeamActivityRepository;
import com.ahmadre.hinata.team.TeamAvatarService;
import com.ahmadre.hinata.team.TeamMembership;
import com.ahmadre.hinata.team.TeamRepository;
import com.ahmadre.hinata.timetracking.ProjectTimeSettings;
import com.ahmadre.hinata.timetracking.TimesheetApproval;
import com.ahmadre.hinata.timetracking.WorkItem;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.aggregation.ArrayOperators;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Cascading deletion of boards, projects and teams, streamed over Server-Sent
 * Events so the client can show live progress. The destructive work runs on a
 * background thread ({@link Async}); each step is reported through a
 * {@link DeletionStream}, which terminates with a {@code done} summary or a
 * localized {@code error}.
 *
 * <p>Invariants honored:
 * <ul>
 *   <li><b>Board</b> — removes only the board and its sprints; issues are kept
 *       and merely detached ({@code sprintId} cleared) so no reference dangles.</li>
 *   <li><b>Project</b> — boards solely owned by the project are deleted, shared
 *       boards/teams are dereferenced; issues are either deleted (with their
 *       comments, activity, work items and stored attachments) or migrated to a
 *       target project; project articles are removed.</li>
 *   <li><b>Team</b> — only the team and its activity feed are removed; projects,
 *       boards and issues survive, members simply lose the team-granted access
 *       (which is computed live from team membership).</li>
 * </ul>
 *
 * <p>Authorization and pre-flight validation happen on the request thread in the
 * controllers (where the security context and request locale live); this service
 * is handed already-authorized entities plus resolved options.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeletionService {

	/** Generous idle timeout; a large cascade may take a while. */
	private static final long TIMEOUT_MS = 30 * 60 * 1000L;

	private final AgileBoardRepository boards;
	private final SprintRepository sprints;
	private final IssueRepository issues;
	private final ProjectRepository projects;
	private final ProjectService projectService;
	private final TeamRepository teams;
	private final TeamActivityRepository teamActivity;
	private final ProjectAvatarService projectAvatars;
	private final TeamAvatarService teamAvatars;
	private final StorageService storage;
	private final MongoTemplate mongo;
	private final MessageSource messages;
	private final com.ahmadre.hinata.issue.IssueWatcherCleanup watcherCleanup;
	private final List<ProjectDeletionHook> projectHooks;
	private final ArticleService articleService;
	private final ViewPreferenceService viewPreferences;

	/** Deletes files and audio, or keeps what an open case still needs (HIN-169). */
	private final com.ahmadre.hinata.storage.StoredObjects storedObjects;

	// ── public types ────────────────────────────────────────────────────────

	public record BoardImpact(String boardName, AgileBoard.Type type, long sprints,
			long affectedIssues) {
	}

	public record ProjectImpact(String projectName, long boards, long sharedBoards, long sprints,
			long issues, long attachments, long articles, long teams,
			List<MigrationTarget> migrationTargets) {
	}

	public record MigrationTarget(String id, String key, String name, String color) {
	}

	public record TeamImpact(String teamName, long members, long projects, long boards,
			long issues) {
	}

	/** Resolved, validated choices for deleting a project that still has issues. */
	public record ProjectDeleteOptions(IssueStrategy strategy, Project target, long issueCount) {
	}

	public enum IssueStrategy { NONE, DELETE, MIGRATE }

	// ── emitter factory ───────────────────────────────────────────────────────

	/** A fresh SSE emitter with an opening comment so proxies flush immediately. */
	public SseEmitter newEmitter() {
		SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
		try {
			emitter.send(SseEmitter.event().comment("connected"));
		}
		catch (IOException ignored) {
			// Client vanished before we even started; the async task will no-op.
		}
		return emitter;
	}

	private DeletionStream stream(SseEmitter emitter, Locale locale) {
		return new DeletionStream(emitter, messages, locale);
	}

	// ── impact (drives the confirmation warnings) ─────────────────────────────

	public BoardImpact boardImpact(AgileBoard board) {
		List<Sprint> boardSprints = sprints.findByBoardIdOrderByStartDateDesc(board.getId());
		long affected = countIssuesInSprints(sprintIds(boardSprints));
		return new BoardImpact(board.getName(), board.getType(), boardSprints.size(), affected);
	}

	public ProjectImpact projectImpact(Project project, User user) {
		String pid = project.getId();
		List<AgileBoard> projectBoards = boards.findByProjectIdsContains(pid);
		long soleBoards = projectBoards.stream().filter(b -> b.getProjectIds().size() <= 1).count();
		long sharedBoards = projectBoards.size() - soleBoards;
		long sprintCount = projectBoards.stream()
				.filter(b -> b.getProjectIds().size() <= 1)
				.mapToLong(b -> sprints.findByBoardIdOrderByStartDateDesc(b.getId()).size())
				.sum();
		long issueCount = issues.countByProjectId(pid);
		long attachments = countAttachments(pid);
		long articleCount = mongo.count(byProjectId(pid), Article.class);
		long teamCount = teams.findByProjectIdsContains(pid).size();
		List<MigrationTarget> targets = projectService.visibleTo(user).stream()
				.filter(p -> !p.getId().equals(pid))
				.map(p -> new MigrationTarget(p.getId(), p.getKey(), p.getName(), p.getColor()))
				.toList();
		return new ProjectImpact(project.getName(), soleBoards, sharedBoards, sprintCount,
				issueCount, attachments, articleCount, teamCount, targets);
	}

	public TeamImpact teamImpact(Team team) {
		List<String> projectIds = team.getProjectIds();
		long boardCount = projectIds.isEmpty() ? 0
				: mongo.count(new Query(Criteria.where("projectIds").in(projectIds)), AgileBoard.class);
		long issueCount = projectIds.isEmpty() ? 0
				: mongo.count(new Query(Criteria.where("projectId").in(projectIds)), Issue.class);
		return new TeamImpact(team.getName(), team.getMembers().size(), projectIds.size(),
				boardCount, issueCount);
	}

	// ── project pre-flight validation (request thread) ────────────────────────

	/**
	 * Validates the caller's choice for a project that still has issues. Returns
	 * the resolved options; throws a localizable {@link ApiException} (surfaced as
	 * a normal HTTP error) if the strategy or migration target is invalid.
	 */
	public ProjectDeleteOptions validateProjectDelete(Project project, User user,
			String strategy, String migrateToProjectId) {
		projectHooks.forEach(hook -> hook.assertDeletable(project));
		long issueCount = issues.countByProjectId(project.getId());
		if (issueCount == 0) {
			return new ProjectDeleteOptions(IssueStrategy.NONE, null, 0);
		}
		if (strategy == null || strategy.isBlank()) {
			throw ApiException.badRequest("error.delete.strategyRequired");
		}
		return switch (strategy.toLowerCase(Locale.ROOT)) {
			case "delete" -> new ProjectDeleteOptions(IssueStrategy.DELETE, null, issueCount);
			case "migrate" -> {
				if (migrateToProjectId == null || migrateToProjectId.isBlank()) {
					throw ApiException.badRequest("error.delete.migrateTargetRequired");
				}
				if (migrateToProjectId.equals(project.getId())) {
					throw ApiException.badRequest("error.delete.sameProject");
				}
				Project target = projectService.get(migrateToProjectId); // 404 if missing
				projectService.assertMember(target, user); // caller must reach the target
				if (target.isArchived()) {
					throw ApiException.badRequest("error.delete.targetArchived");
				}
				yield new ProjectDeleteOptions(IssueStrategy.MIGRATE, target, issueCount);
			}
			default -> throw ApiException.badRequest("error.delete.invalidStrategy");
		};
	}

	// ── streaming entry points (async) ────────────────────────────────────────

	@Async
	public void deleteBoard(AgileBoard board, Locale locale, SseEmitter emitter) {
		DeletionStream progress = stream(emitter, locale);
		try {
			progress.done(deleteBoardCascade(board, progress));
		}
		catch (ApiException ex) {
			progress.failed(ex);
		}
		catch (Exception ex) {
			log.error("Board deletion failed for {}", board.getId(), ex);
			progress.failedUnexpected();
		}
	}

	@Async
	public void deleteProject(Project project, ProjectDeleteOptions options, Locale locale,
			SseEmitter emitter) {
		DeletionStream progress = stream(emitter, locale);
		try {
			progress.done(deleteProjectCascade(project, options, progress));
		}
		catch (ApiException ex) {
			progress.failed(ex);
		}
		catch (Exception ex) {
			log.error("Project deletion failed for {}", project.getId(), ex);
			progress.failedUnexpected();
		}
	}

	@Async
	public void deleteTeam(Team team, Locale locale, SseEmitter emitter) {
		DeletionStream progress = stream(emitter, locale);
		try {
			progress.done(deleteTeamCascade(team, progress));
		}
		catch (ApiException ex) {
			progress.failed(ex);
		}
		catch (Exception ex) {
			log.error("Team deletion failed for {}", team.getId(), ex);
			progress.failedUnexpected();
		}
	}

	/** Non-streaming board delete (legacy {@code DELETE} endpoint) — same cascade. */
	public void deleteBoardNow(AgileBoard board) {
		deleteBoardCascade(board, DeletionStream.noop());
	}

	// ── cascades ──────────────────────────────────────────────────────────────

	private Map<String, Object> deleteBoardCascade(AgileBoard board, DeletionStream progress) {
		List<Sprint> boardSprints = sprints.findByBoardIdOrderByStartDateDesc(board.getId());
		List<String> sprintIds = sprintIds(boardSprints);

		// 1. Detach issues — keep them, just clear the dangling sprint reference.
		long detached = countIssuesInSprints(sprintIds);
		if (!sprintIds.isEmpty()) {
			progress.progress("detachingIssues", 0, 1);
			mongo.updateMulti(new Query(Criteria.where("sprintId").in(sprintIds)),
					new Update().set("sprintId", null), Issue.class);
		}
		progress.progress("detachingIssues", 1, 1);

		// 2. Delete the board's sprints.
		progress.progress("deletingSprints", 0, boardSprints.size());
		if (!boardSprints.isEmpty()) {
			sprints.deleteAll(boardSprints);
			forgetSprintBudgets(boardSprints);
		}
		progress.progress("deletingSprints", boardSprints.size(), boardSprints.size());

		// 3. Delete the board itself.
		progress.step("deletingBoard");
		boards.deleteById(board.getId());
		viewPreferences.forgetBoards(List.of(board.getId()));

		return summary(Map.of(
				"sprints", boardSprints.size(),
				"detachedIssues", detached));
	}

	private Map<String, Object> deleteProjectCascade(Project project, ProjectDeleteOptions options,
			DeletionStream progress) {
		String pid = project.getId();
		// Asked again: an invoice may have been issued since the deletion was requested.
		projectHooks.forEach(hook -> hook.assertDeletable(project));
		List<Issue> projectIssues = issues.findByProjectId(pid, Pageable.unpaged()).getContent();
		// Anything still queued for a watcher of this project would otherwise be
		// mailed minutes after the project stopped existing. Run first, so a
		// migration strategy carries no stale subscriptions into the target either.
		//
		// When the issues are about to be deleted outright there is nothing to carry
		// anywhere: clearing their watcher lists would be one write per issue,
		// discarded microseconds later by the removal itself — twenty thousand
		// updates, oplog entries and index writes for a twenty-thousand-issue
		// project, for no effect. Only the queued mail outlives them.
		if (options.strategy() == IssueStrategy.DELETE) {
			watcherCleanup.discardQueuedMail(pid);
		}
		else {
			watcherCleanup.clearProject(pid);
		}

		switch (options.strategy()) {
			case DELETE -> deleteIssues(projectIssues, pid, progress);
			case MIGRATE -> migrateIssues(projectIssues, pid, options.target(), progress);
			case NONE -> { /* no issues to handle */ }
		}

		int boardsDeleted = cleanBoards(pid, progress);
		int teamsDetached = detachTeams(pid, progress);
		long articles = deleteArticles(pid, progress);

		// The project's time settings — a budget, an approval rhythm — are reachable
		// only through the project that just went. Named here rather than left to
		// a listener so the cascade is one story in one place, and so a project
		// deleted while the module is switched off is still cleaned up.
		mongo.remove(byProjectId(pid), ProjectTimeSettings.class);
		// Its timesheet submissions, for the same reason and with one of its own:
		// a submission freezes the entries it covers, and a row whose project no
		// longer exists would freeze them against a lead nobody can reach. The
		// entries themselves survive or go with the issue strategy above; this only
		// removes the statement that they had been handed in.
		mongo.remove(byProjectId(pid), TimesheetApproval.class);

		projectHooks.forEach(hook -> hook.projectDeleted(pid));
		// Optional modules that keep records per project (shift planning) listen for this
		// rather than being named here.
		projectService.announceDeleted(pid);

		progress.step("deletingProject");
		projects.deleteById(pid);
		// The uploaded avatar is reachable only through the row that just went
		// away; best-effort so an unreachable store can't fail the cascade.
		projectAvatars.deleteStoredObject(pid);

		return summary(Map.of(
				"issues", projectIssues.size(),
				"strategy", options.strategy().name(),
				"boardsDeleted", boardsDeleted,
				"teamsDetached", teamsDetached,
				"articles", articles));
	}

	private Map<String, Object> deleteTeamCascade(Team team, DeletionStream progress) {
		// Access is derived live from membership, so removing the team revokes it —
		// nothing to rewrite on projects/issues. Report the step for the user.
		progress.step("revokingAccess");
		progress.step("deletingActivity");
		teamActivity.deleteByTeamId(team.getId());
		progress.step("deletingTeam");
		teams.delete(team);
		// Same reasoning as the project cascade: no row, no way back to the object.
		teamAvatars.deleteStoredObject(team.getId());
		return summary(Map.of(
				"members", team.getMembers().size(),
				"projects", team.getProjectIds().size()));
	}

	// ── project sub-steps ─────────────────────────────────────────────────────

	private void deleteIssues(List<Issue> projectIssues, String pid, DeletionStream progress) {
		int total = projectIssues.size();
		progress.progress("deletingIssues", 0, total);
		List<String> issueIds = new ArrayList<>(total);
		int done = 0;
		for (Issue issue : projectIssues) {
			deleteStoredAttachments(issue);
			issueIds.add(issue.getId());
			progress.progress("deletingIssues", ++done, total);
		}
		if (!issueIds.isEmpty()) {
			Query byIssue = new Query(Criteria.where("issueId").in(issueIds));
			// Free voice-comment audio blobs before the bulk row delete — a plain
			// deleteByIssueId would drop the comments and orphan every S3
			// object they reference (best-effort; storage.delete logs on failure).
			freeVoiceBlobs(projectIssues, issueIds);
			mongo.remove(byIssue, IssueComment.class);
			mongo.remove(byIssue, IssueActivity.class);
			// Remove IssueLink rows referencing these issues so no dangling link
			// survives the project deletion (mirrors IssueService.deleteLinksOf).
			mongo.remove(new Query(new Criteria().orOperator(
					Criteria.where("sourceId").in(issueIds),
					Criteria.where("targetId").in(issueIds))),
					com.ahmadre.hinata.issue.IssueLink.class);
		}
		// Reclaim git dev-info documents keyed by this project.
		mongo.remove(byProjectId(pid), com.ahmadre.hinata.git.GitDevInfo.class);
		mongo.remove(byProjectId(pid), WorkItem.class);
		mongo.remove(byProjectId(pid), Issue.class);
	}

	/** Best-effort delete of every voice blob held by the given issues' comments. */
	private void freeVoiceBlobs(List<Issue> projectIssues, List<String> issueIds) {
		if (!storage.isConfigured()) {
			return;
		}
		Map<String, Issue> byId = new HashMap<>();
		projectIssues.forEach(issue -> byId.put(issue.getId(), issue));
		Query voiceComments = new Query(Criteria.where("issueId").in(issueIds)
				.and("voice.objectKey").exists(true).ne(null));
		com.ahmadre.hinata.storage.StoredObjects.Batch voices = storedObjects.batch();
		for (IssueComment c : mongo.find(voiceComments, IssueComment.class)) {
			voices.voiceOf(byId.get(c.getIssueId()), c);
		}
		voices.release();
	}

	private void migrateIssues(List<Issue> projectIssues, String pid, Project target,
			DeletionStream progress) {
		int total = projectIssues.size();
		progress.progress("migratingIssues", 0, total);
		Set<String> targetStates = new HashSet<>(target.workflowStateNames());
		String fallbackState = target.workflowStateNames().get(0);
		int done = 0;
		for (Issue issue : projectIssues) {
			long number = projectService.nextIssueNumber(target.getId());
			Update update = new Update()
					.set("projectId", target.getId())
					.set("numberInProject", number)
					.set("readableId", target.getKey() + "-" + number)
					.set(IssueSearchText.FIELD, IssueSearchText.of(target.getKey() + "-" + number, issue.getTitle(),
							issue.getTags()))
					// Sprints belong to (soon-to-be-removed) boards of the old project.
					.set("sprintId", null);
			if (!targetStates.contains(issue.getState())) {
				update.set("state", fallbackState);
			}
			mongo.updateFirst(new Query(Criteria.where("_id").is(issue.getId())), update, Issue.class);
			// Keep the denormalized project on the issue's work items in step.
			mongo.updateMulti(new Query(Criteria.where("issueId").is(issue.getId())),
					new Update().set("projectId", target.getId()), WorkItem.class);
			progress.progress("migratingIssues", ++done, total);
		}
		// Entries that belong to the project but to no issue any more (their
		// issue was deleted earlier) would otherwise keep pointing at a project
		// that is about to vanish. They move with the rest of the project's time.
		mongo.updateMulti(new Query(Criteria.where("projectId").is(pid).and("issueId").is(null)),
				new Update().set("projectId", target.getId()), WorkItem.class);
		// Whoever an issue was shared with and who belongs to the target project needs the
		// share no longer (HIN-136).
		Set<String> shared = new HashSet<>();
		projectIssues.forEach(issue -> {
			if (issue.getParticipantIds() != null) shared.addAll(issue.getParticipantIds());
		});
		watcherCleanup.endSharesOfMembers(target.getId(), shared);
	}

	/** Deletes boards solely owned by the project; dereferences shared boards. */
	private int cleanBoards(String pid, DeletionStream progress) {
		List<AgileBoard> projectBoards = boards.findByProjectIdsContains(pid);
		progress.progress("cleaningBoards", 0, projectBoards.size());
		List<String> deleted = new ArrayList<>();
		int done = 0;
		for (AgileBoard board : projectBoards) {
			if (board.getProjectIds().size() <= 1) {
				List<Sprint> boardSprints = sprints.findByBoardIdOrderByStartDateDesc(board.getId());
				if (!boardSprints.isEmpty()) {
					sprints.deleteAll(boardSprints);
					forgetSprintBudgets(boardSprints);
				}
				boards.deleteById(board.getId());
				deleted.add(board.getId());
			}
			else {
				board.getProjectIds().remove(pid);
				boards.save(board);
			}
			progress.progress("cleaningBoards", ++done, projectBoards.size());
		}
		viewPreferences.forgetBoards(deleted);
		return deleted.size();
	}

	/** Detaches the project from every team that owns it and from member access. */
	private int detachTeams(String pid, DeletionStream progress) {
		List<Team> owners = teams.findByProjectIdsContains(pid);
		progress.progress("detachingTeams", 0, owners.size());
		int done = 0;
		for (Team team : owners) {
			team.getProjectIds().remove(pid);
			for (TeamMembership member : team.getMembers()) {
				ProjectAccess access = member.getAccess();
				if (access != null && access.getScope() == ProjectAccess.Scope.SOME
						&& access.getProjectIds() != null) {
					access.getProjectIds().remove(pid);
				}
			}
			teams.save(team);
			progress.progress("detachingTeams", ++done, owners.size());
		}
		return owners.size();
	}

	private long deleteArticles(String pid, DeletionStream progress) {
		progress.progress("deletingArticles", 0, 1);
		long count = articleService.deleteAllOfProject(pid);
		progress.progress("deletingArticles", 1, 1);
		return count;
	}

	private void deleteStoredAttachments(Issue issue) {
		// Files and previews both: a thumbnail left behind would outlive the issue with nothing
		// left to reference it.
		storedObjects.deleteAttachmentObjects(issue);
	}

	// ── helpers ───────────────────────────────────────────────────────────────

	private static List<String> sprintIds(List<Sprint> boardSprints) {
		return boardSprints.stream().map(Sprint::getId).toList();
	}

	private long countIssuesInSprints(List<String> sprintIds) {
		if (sprintIds.isEmpty()) {
			return 0;
		}
		return mongo.count(new Query(Criteria.where("sprintId").in(sprintIds)), Issue.class);
	}

	private long countAttachments(String pid) {
		Aggregation aggregation = Aggregation.newAggregation(
				Aggregation.match(Criteria.where("projectId").is(pid)),
				Aggregation.project()
						.and(ArrayOperators.Size.lengthOfArray("attachments")).as("n"),
				Aggregation.group().sum("n").as("total"));
		AggregationResults<org.bson.Document> result =
				mongo.aggregate(aggregation, "issues", org.bson.Document.class);
		org.bson.Document row = result.getUniqueMappedResult();
		return row != null && row.get("total") instanceof Number total ? total.longValue() : 0;
	}

	private static Query byProjectId(String pid) {
		return new Query(Criteria.where("projectId").is(pid));
	}

	private static Map<String, Object> summary(Map<String, Object> values) {
		return new LinkedHashMap<>(values);
	}

	/** A deleted sprint's time budget goes with it (HIN-156), as a project's time settings do. */
	private void forgetSprintBudgets(List<Sprint> gone) {
		mongo.remove(Query.query(Criteria.where("sprintId").in(gone.stream().map(Sprint::getId).toList())),
				com.ahmadre.hinata.timetracking.SprintTimeSettings.class);
	}
}
