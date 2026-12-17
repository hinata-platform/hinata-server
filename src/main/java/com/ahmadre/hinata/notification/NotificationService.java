package com.ahmadre.hinata.notification;

import com.ahmadre.hinata.block.BlockService;
import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.issue.IssueComment;
import com.ahmadre.hinata.issue.IssueReach;
import com.ahmadre.hinata.me.NotificationPreferences;
import com.ahmadre.hinata.project.ProjectReach;
import com.ahmadre.hinata.richtext.RichTextService;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Fan-out for issue events: persists in-app notifications and sends e-mails.
 * Push (FCM) hooks in here once configured in the admin area.
 */
@Service
@RequiredArgsConstructor
public class NotificationService {

	private final NotificationRepository notifications;
	private final UserRepository users;
	private final MailService mail;
	private final PushService push;
	private final GatewayService gateway;
	private final RichTextService richText;
	// Decides per recipient whether a project-scoped link resolves for them. Injected as
	// the rule component, not ProjectService — that service depends on this one.
	private final ProjectReach reach;
	// The same question about one issue: its project's people plus whoever it is shared with
	// (HIN-136). Every notice about an issue asks this one; project reach is for project links.
	private final IssueReach issueReach;
	private final IssueChangeRenderer changeRenderer;
	private final com.ahmadre.hinata.common.UserWords words;
	private final NotificationDays days;
	// Where the watchers' change mails go instead of the mail server; the bell and
	// the push still fire from here, immediately.
	private final IssueDigestService digests;
	// Who blocks the person acting (HIN-168): asked once per notice an actor causes, and the
	// answer is taken out of every recipient set built after it.
	private final BlockService blocks;


	/** Notify each given assignee (except the actor) that the issue is theirs. */
	public void notifyAssigned(Issue issue, User actor, java.util.Collection<String> assigneeIds) {
		Set<String> recipients = new HashSet<>(assigneeIds != null ? assigneeIds : Set.of());
		if (actor != null) recipients.remove(actor.getId());
		if (recipients.isEmpty()) return;
		// The notice carries the issue's key and title, so it goes only to people who
		// can open the project, whatever reached the assignee list.
		recipients.retainAll(issueReach.whoCanSee(issue, recipients));
		if (recipients.isEmpty()) return;
		deliver(recipients, Notification.Type.ISSUE_ASSIGNED,
				locale -> words.in(locale, "notify.issueAssigned.title", issue.getReadableId()),
				locale -> issue.getTitle(), // user content — same in every language
				issueLink(issue), issue);
	}

	/**
	 * Tells {@code participantId} that {@code actor} shared the issue with them. The bell always;
	 * push and mail as their "assigned" preference says. The link is theirs to follow: the share
	 * that triggers this notice is what lets them open the issue.
	 */
	public void notifyShared(Issue issue, User actor, String participantId) {
		if (participantId == null || (actor != null && participantId.equals(actor.getId()))) return;
		String actorName = actor == null ? "" : actor.getDisplayName() != null ? actor.getDisplayName()
				: actor.getUsername();
		deliver(Set.of(participantId), Notification.Type.ISSUE_SHARED,
				locale -> words.in(locale, "notify.issueShared.title", actorName, issue.getReadableId()),
				locale -> issue.getTitle(), // user content — same in every language
				issueLink(issue));
	}

	/**
	 * Notifies a project's members that a new issue landed via inbound e-mail
	 * ingestion. There is no human actor — the sender is an external e-mail
	 * address — so every active member is a recipient. Delivery is gated by each
	 * member's {@code ingest} channel preference (default: push on, e-mail off).
	 */
	public void notifyIssueIngested(Issue issue, java.util.Collection<String> memberIds, String senderEmail) {
		Set<String> recipients = new HashSet<>(memberIds != null ? memberIds : Set.of());
		if (recipients.isEmpty()) return;
		boolean hasSender = senderEmail != null && !senderEmail.isBlank()
				&& !"unknown".equalsIgnoreCase(senderEmail);
		deliver(recipients, Notification.Type.ISSUE_INGESTED,
				locale -> words.in(locale, "notify.issueIngested.title", issue.getReadableId()),
				locale -> hasSender
						? words.in(locale, "notify.issueIngested.body", senderEmail, issue.getTitle())
						: issue.getTitle(),
				issueLink(issue), issue);
	}

	/**
	 * The one notice an update sends: everything that changed, in a single
	 * message, to everyone with a stake in the issue.
	 *
	 * <p>One notification per update operation, not one per field — a user who
	 * re-prioritises an issue and moves it to another sprint in the same save
	 * causes one interruption, not two. And the interruption says what happened:
	 * the previous behaviour let an assignment silently swallow a state change and
	 * ignored every other field entirely.
	 *
	 * <p>{@code alreadyNotified} names the recipients this same update has already
	 * reached with a more specific notice (an assignment, a mention). They are
	 * skipped rather than told twice, exactly as {@code notifyComment} treats a
	 * mention as superseding the watcher notice.
	 */
	public void notifyUpdated(Issue issue, List<FieldChange> changes, User actor,
			Set<String> alreadyNotified) {
		List<FieldChange> collapsed = FieldChange.collapse(changes);
		if (collapsed.isEmpty()) return;
		Audience audience = audienceFor(issue, actor);
		Set<String> watchers = new HashSet<>(audience.watchers());
		Set<String> stakeholders = new HashSet<>(audience.stakeholders());
		if (alreadyNotified != null) {
			watchers.removeAll(alreadyNotified);
			stakeholders.removeAll(alreadyNotified);
		}
		Set<String> recipients = new HashSet<>(watchers);
		recipients.addAll(stakeholders);
		if (actor != null) {
			recipients.removeAll(blocks.blockersOf(actor.getId()));
		}
		if (recipients.isEmpty()) return;
		// Watchers were filtered for access by audienceFor; assignees and the
		// reporter deliberately were not (see linkFor), so this set is not empty
		// only because somebody is on an issue in a project they cannot open —
		// most often an e-mail-ingested ticket attributed to its sender. They still
		// hear that their own request moved, but not what the issue now says: a
		// notice that quoted the body would hand them through the inbox exactly the
		// content the project answers with a 403.
		Set<String> reachable = issueReach.whoCanSee(issue, recipients);
		Set<String> unreachable = new HashSet<>(recipients);
		unreachable.removeAll(reachable);
		recipients.retainAll(reachable);
		// Somebody the issue is only shared with reads it, not the project's planning: a sprint
		// change is left out of what they are told (HIN-136).
		Set<String> participantsOnly = participantsOnly(issue, recipients);
		recipients.removeAll(participantsOnly);

		if (!recipients.isEmpty()) {
			deliverChanges(issue, collapsed, recipients, watchers, true);
		}
		if (!participantsOnly.isEmpty()) {
			List<FieldChange> withoutPlanning = collapsed.stream()
					.filter(change -> !IssueChangeDiff.SPRINT.equals(change.field())).toList();
			if (!withoutPlanning.isEmpty()) {
				deliverChanges(issue, withoutPlanning, participantsOnly, watchers, true);
			}
		}
		if (!unreachable.isEmpty()) {
			deliverChanges(issue, collapsed, unreachable, watchers, false);
		}
	}

	/**
	 * Those of {@code recipients} who see {@code issue} only because it is shared with them:
	 * the project question is asked about its participants alone, usually nobody.
	 */
	private Set<String> participantsOnly(Issue issue, Set<String> recipients) {
		Set<String> shared = new HashSet<>();
		for (String id : recipients) {
			if (IssueReach.isParticipant(issue, id)) shared.add(id);
		}
		if (!shared.isEmpty()) shared.removeAll(reach.whoCanSee(issue.getProjectId(), shared));
		return shared;
	}

	/**
	 * One fan-out of an update, to recipients who share an answer to "may they be
	 * told what the issue says".
	 *
	 * @param withBodyText whether the notice may quote the description. False for
	 *                     a recipient who cannot open the issue, whose notice then
	 *                     carries every other field and reports the description as
	 *                     having changed — which is all it ever said.
	 */
	private void deliverChanges(Issue issue, List<FieldChange> changes, Set<String> recipients,
			Set<String> watchers, boolean withBodyText) {
		// Rendered once per language, not once per recipient, and not once per
		// surface either: the mail's diff, the push body and the bell entry are three
		// views of one render. Resolving a change list costs a read per value (a
		// display name, a sprint name, a parent's key), and however many watchers an
		// issue has there are only ever as many distinct renders as they read
		// languages. The map is only ever touched from deliver()'s own loop.
		Map<Locale, List<IssueChangeRenderer.Line>> rendered = new HashMap<>();
		Function<Locale, List<IssueChangeRenderer.Line>> diff = locale ->
				rendered.computeIfAbsent(locale, language -> withBodyText
						? changeRenderer.lines(changes, language)
						: changeRenderer.linesWithoutBodyText(changes, language));
		deliver(recipients, Notification.Type.ISSUE_UPDATED,
				locale -> words.in(locale, "notify.issueUpdated.title", issue.getReadableId()),
				// The bell entry and the push body get the one-line form of the very
				// same diff the mail paints, so the three never tell different stories.
				locale -> changeRenderer.summaryOf(diff.apply(locale), locale),
				issueLink(issue), LinkScope.issue(issue),
				new Routing(
						// A watcher subscribed themselves and switches that off under
						// "watching"; an assignee or the reporter is on the issue by
						// assignment, which is the "status" setting. Same notification,
						// two different reasons to receive it — so two different toggles.
						userId -> watchers.contains(userId)
								? NotificationPreferences.WATCHING
								: eventId(Notification.Type.ISSUE_UPDATED),
						// Only the watcher stream is bundled. An assignee's mail keeps
						// arriving at the moment of the change, as it always has.
						recipient -> watchers.contains(recipient.getId())
								&& digests.queue(issue, recipient, changes),
						// An assignee's or the reporter's mail is sent at the moment of
						// the change, so it is the one that has to carry the diff itself;
						// the watchers' bundled mail renders its own from the queue. A
						// recipient who cannot open the issue gets no table at all — the
						// one-line body is exactly what they received before there was
						// one, and a table of every field is more than that.
						withBodyText ? diff::apply : locale -> null, issue.getId()));
	}

	/** As {@link #notifyUpdated(Issue, List, User, Set)} with nobody pre-notified. */
	public void notifyUpdated(Issue issue, List<FieldChange> changes, User actor) {
		notifyUpdated(issue, changes, actor, Set.of());
	}

	/**
	 * Fan-out for a new comment. Users named with an {@code @}-mention get a
	 * direct {@code MENTION} notification; the author of the comment a reply
	 * answers gets a {@code COMMENT_REPLY} notification; the issue's watchers get
	 * the broader {@code ISSUE_COMMENTED} notice. Each stronger notice supersedes
	 * the weaker one for the same recipient (mention &gt; reply &gt; watcher), so
	 * nobody is pinged twice. The comment author never notifies themselves.
	 */
	public void notifyComment(Issue issue, User author, IssueComment comment) {
		String doc = comment == null ? null : comment.getTextDoc();
		String preview = preview(doc);
		// One question for the whole comment: who blocks its author hears of it on no path.
		Set<String> blockers = blocks.blockersOf(author.getId());
		Set<String> mentioned = new HashSet<>(richText.mentionedUsers(doc));
		mentioned.remove(author.getId());
		mentioned.removeAll(blockers);
		mentionAll(issue, author, mentioned, preview, comment == null ? issue.getId() : comment.getId());
		// Everyone already directly notified about this comment — start with the
		// mentioned users, then add the reply target so the watcher notice below
		// skips them too. Who blocks the author counts as told.
		Set<String> notified = new HashSet<>(mentioned);
		notified.addAll(blockers);
		notifyReply(issue, author, comment, preview, notified);
		Set<String> watchers = watchersWithout(issue, author);
		watchers.removeAll(notified);
		if (!watchers.isEmpty()) {
			// Lead with a teaser of the comment itself so the recipient can triage
			// straight from the push/e-mail; fall back to the issue title when the
			// comment has no readable text (e.g. attachment-only).
			deliver(watchers, Notification.Type.ISSUE_COMMENTED,
					locale -> words.in(locale, "notify.issueComment.title", issue.getReadableId()),
					locale -> preview.isBlank()
							? words.in(locale, "notify.mention.body", author.getDisplayName(),
									issue.getTitle())
							: words.in(locale, "notify.preview.body", author.getDisplayName(), preview),
					issueLink(issue), LinkScope.issue(issue),
					Routing.of(Notification.Type.ISSUE_COMMENTED).from(comment == null ? issue.getId() : comment.getId()));
		}
	}

	/**
	 * Notifies the author of the comment a reply answers ({@code COMMENT_REPLY}),
	 * deep-linking straight to the new reply. No-op for a top-level comment, a
	 * self-reply, or when that author was already {@code @}-mentioned in the same
	 * reply (the mention supersedes). The recipient is added to {@code notified}
	 * so the broader watcher notice skips them. Shares the {@code mentions}
	 * preference event — the setting already reads "mentions you or replies to
	 * your comment", so replies honour the same toggle.
	 */
	private void notifyReply(Issue issue, User actor, IssueComment comment, String preview,
			Set<String> notified) {
		if (comment == null) return;
		String recipient = comment.getReplyToAuthorId();
		if (recipient == null || recipient.isBlank()) return; // top-level comment
		if (recipient.equals(actor.getId())) return; // replying to oneself
		if (!notified.add(recipient)) return; // already mentioned — don't double-ping
		// Somebody who has lost the issue (left a share, left the project) is not quoted to.
		if (!issueReach.whoCanSee(issue, Set.of(recipient)).contains(recipient)) return;
		boolean hasPreview = preview != null && !preview.isBlank();
		deliver(Set.of(recipient), Notification.Type.COMMENT_REPLY,
				locale -> words.in(locale, "notify.commentReply.title", actor.getDisplayName(),
						issue.getReadableId()),
				locale -> hasPreview
						? words.in(locale, "notify.preview.body", actor.getDisplayName(), preview)
						: words.in(locale, "notify.commentReply.body", actor.getDisplayName(),
								issue.getTitle()),
				commentLink(issue, comment.getId()), LinkScope.issueKnown(issue, Set.of(recipient)),
				Routing.of(Notification.Type.COMMENT_REPLY).from(comment.getId()));
	}

	/**
	 * Sends a direct {@code MENTION} notification to each given user (excluding the
	 * actor, who never notifies themselves). Used for mentions in comments and in
	 * the issue description.
	 */
	public void notifyMentions(Issue issue, User actor, Set<String> mentionedIds) {
		notifyMentions(issue, actor, mentionedIds, null);
	}

	/**
	 * As {@link #notifyMentions(Issue, User, Set)}, but surfaces a short plain-text
	 * {@code preview} of the surrounding text (the comment or description) in the
	 * notification body so the recipient sees what they were mentioned about. A
	 * blank preview falls back to the generic issue-title wording.
	 */
	public void notifyMentions(Issue issue, User actor, Set<String> mentionedIds, String preview) {
		if (actor == null) return; // system/seed authored — no human to attribute
		Set<String> recipients = new HashSet<>(mentionedIds);
		recipients.remove(actor.getId());
		if (recipients.isEmpty()) return;
		recipients.removeAll(blocks.blockersOf(actor.getId()));
		mentionAll(issue, actor, recipients, preview, issue.getId());
	}

	/**
	 * The mention notices for [mentionedIds], with the actor and their blockers already out.
	 * [sourceId] is the comment or the issue whose text the notice quotes.
	 */
	private void mentionAll(Issue issue, User actor, Set<String> mentionedIds, String preview, String sourceId) {
		Set<String> recipients = new HashSet<>(mentionedIds);
		if (recipients.isEmpty()) return;
		// A mention of somebody who cannot open the issue stays silent: the notice quotes the
		// text around it. The app offers to share the issue with them instead.
		recipients.retainAll(issueReach.whoCanSee(issue, recipients));
		if (recipients.isEmpty()) return;
		Set<String> mayFollow = Set.copyOf(recipients);
		boolean hasPreview = preview != null && !preview.isBlank();
		deliver(recipients, Notification.Type.MENTION,
				locale -> words.in(locale, "notify.mention.title", actor.getDisplayName(),
						issue.getReadableId()),
				locale -> hasPreview
						? words.in(locale, "notify.preview.body", actor.getDisplayName(), preview)
						: words.in(locale, "notify.mention.body", actor.getDisplayName(),
								issue.getTitle()),
				issueLink(issue), LinkScope.issueKnown(issue, mayFollow),
				Routing.of(Notification.Type.MENTION).from(sourceId));
	}

	/**
	 * Notifies users who are mentioned in {@code after} but were not already
	 * mentioned in {@code before} — so creating or editing a description pings only
	 * the newly added mentions, never re-pinging existing ones on unrelated edits.
	 *
	 * @return the ids that were pinged, so the caller can keep the broader change
	 *         notice from reaching the same people twice for one save
	 */
	public Set<String> notifyNewMentions(Issue issue, User actor, String before, String after) {
		Set<String> added = new HashSet<>(richText.mentionedUsers(after));
		added.removeAll(richText.mentionedUsers(before));
		if (added.isEmpty()) return Set.of();
		notifyMentions(issue, actor, added, preview(after));
		return added;
	}

	/** Max characters of comment/description text surfaced in a notification preview. */
	private static final int PREVIEW_MAX = 160;

	/**
	 * Renders a stored Lexical document into a short, single-line plain-text teaser
	 * fit for a push body, e-mail and bell entry: a user mention becomes
	 * {@code @DisplayName}, everything else contributes the words a reader would
	 * see, whitespace is collapsed and the result is truncated with an ellipsis.
	 * Never returns {@code null}. The output is consumed only as plain text — the
	 * e-mail layer HTML-escapes it and the push layer JSON-escapes it — so this is
	 * about readability, not sanitisation.
	 *
	 * <p>Reading the document rather than a markdown string is what keeps the
	 * teaser free of syntax characters without a pile of stripping regexes: there
	 * is no syntax in the document to strip.
	 */
	String preview(String doc) {
		String s = richText.plainText(doc, (type, node) -> {
			if (!"smartlink".equals(type)) return null;
			if (!"user".equals(node.path("kind").asText(""))) return null;
			return "@" + mentionName(node.path("targetId").asText("").trim());
		});
		s = s.replaceAll("\\s+", " ").trim();
		if (s.length() > PREVIEW_MAX) {
			s = s.substring(0, PREVIEW_MAX - 1).trim() + "…";
		}
		return s;
	}

	/** Display name for a mentioned user id, or a neutral fallback if unknown. */
	private String mentionName(String userId) {
		if (userId.isEmpty()) return "someone";
		return users.findById(userId).map(User::getDisplayName).orElse("someone");
	}

	// --- Team membership events ----------------------------------------------
	// Fan-out to the single affected user (in-app + e-mail), localized to their
	// own UI language. [teamName]/[teamId] are passed in so the caller need not
	// expose the Team type to this package.

	public void notifyAddedToTeam(String userId, String teamId, String teamName) {
		users.findById(userId).filter(User::isActive).ifPresent(user -> {
			String title = words.of(user, "notify.teamAdded.title");
			String body = words.of(user, "notify.teamAdded.body", teamName);
			deliverGated(user, Notification.Type.TEAM_ADDED, title, body, teamLink(teamId));
		});
	}

	public void notifyTeamRoleChanged(String userId, String teamId, String teamName, boolean admin) {
		users.findById(userId).filter(User::isActive).ifPresent(user -> {
			String title = words.of(user, "notify.teamRole.title");
			String body = words.of(user,
					admin ? "notify.teamRole.admin" : "notify.teamRole.member", teamName);
			deliverOne(user, Notification.Type.TEAM_ROLE_CHANGED, title, body, teamLink(teamId));
		});
	}

	public void notifyRemovedFromTeam(String userId, String teamName) {
		users.findById(userId).filter(User::isActive).ifPresent(user -> {
			String title = words.of(user, "notify.teamRemoved.title");
			String body = words.of(user, "notify.teamRemoved.body", teamName);
			deliverOne(user, Notification.Type.TEAM_REMOVED, title, body, null);
		});
	}

	/**
	 * Notifies a user that they were added to a project (in-app + e-mail + push),
	 * localized to their own UI language. Mirrors {@link #notifyAddedToTeam}: the
	 * caller passes the project name/id so this package need not depend on the
	 * project type. No-op for unknown or deactivated users.
	 */
	public void notifyAddedToProject(String userId, String projectId, String projectName) {
		users.findById(userId).filter(User::isActive).ifPresent(user -> {
			String title = words.of(user, "notify.projectAdded.title");
			String body = words.of(user, "notify.projectAdded.body", projectName);
			deliverGated(user, Notification.Type.PROJECT_ADDED, title, body, projectLink(projectId));
		});
	}

	/**
	 * Tells someone the server ended a timer that had been running for a day.
	 *
	 * <p>Deliberately says nothing else. R7 of the epic rules out anything that
	 * reads as observing how a person works, and a message naming the project,
	 * the hours or the time of day would be exactly that — on a push notification,
	 * on a lock screen, in front of whoever is standing there. What happened is
	 * that a clock was left running; that is all this says, and the entry itself
	 * is one tap away for the person it belongs to.
	 */
	public void notifyTimerAutoStopped(User owner) {
		if (owner == null || !owner.isActive()) return;
		String title = words.of(owner, "notify.timerAutoStopped.title");
		String body = words.of(owner, "notify.timerAutoStopped.body");
		deliverGated(owner, Notification.Type.TIME_TIMER_AUTO_STOPPED, title, body, "/time");
	}

	/** Which way a submission went, for the one notification that reports it. */
	public enum TimesheetEvent {
		APPROVED(Notification.Type.TIMESHEET_APPROVED, "approved"),
		REJECTED(Notification.Type.TIMESHEET_REJECTED, "rejected"),
		REOPENED(Notification.Type.TIMESHEET_REOPENED, "reopened");

		private final Notification.Type type;
		private final String key;

		TimesheetEvent(Notification.Type type, String key) {
			this.type = type;
			this.key = key;
		}
	}

	/**
	 * Tells a project's approvers that somebody has handed a period in.
	 *
	 * <p>Names the person and nothing else. Not the hours, not the project, not the
	 * span — R7, and a push notification is read by whoever is holding the phone.
	 * The submitter is never in {@code recipients}; the caller removes them, because
	 * it is the caller that knows who acted.
	 */
	public void notifyTimesheetSubmitted(Set<String> recipients, String submitter, String link) {
		if (recipients == null || recipients.isEmpty()) return;
		deliver(recipients, Notification.Type.TIMESHEET_SUBMITTED,
				locale -> words.in(locale, "notify.timesheetSubmitted.title"),
				locale -> words.in(locale, "notify.timesheetSubmitted.body", submitter),
				locale -> words.in(locale, "notify.timesheet.push"),
				link, LinkScope.NONE, Routing.of(Notification.Type.TIMESHEET_SUBMITTED));
	}

	/**
	 * Tells somebody what became of the period they handed in.
	 *
	 * <p>{@code period} is the span in ISO and is rendered as a date range — never
	 * as a week number, and never with the word "week" in it: how often timesheets
	 * are submitted is the operator's decision, and a sentence that assumed a
	 * rhythm would be wrong on most instances. A rejection or a reopen carries its
	 * reason in-app and in the mail; the push says only that a decision exists.
	 */
	public void notifyTimesheetDecided(User owner, TimesheetEvent event, String period,
			String link) {
		if (owner == null || !owner.isActive()) return;
		String title = words.of(owner, "notify.timesheet." + event.key + ".title");
		String body = words.of(owner, "notify.timesheet." + event.key + ".body", period);
		deliverGated(owner, event.type, title, body,
				words.of(owner, "notify.timesheet.push"), link);
	}

	/**
	 * Tells whoever can lift a freeze that somebody has asked them to.
	 *
	 * <p>The request itself changes nothing — that is the point of it — so this is
	 * the whole of its effect, and it has to reach somebody or the right it serves
	 * (Art. 16 DSGVO) would be a button with no recipient.
	 */
	public void notifyTimeCorrectionRequested(Set<String> recipients, String requester,
			String link) {
		if (recipients == null || recipients.isEmpty()) return;
		deliver(recipients, Notification.Type.TIME_CORRECTION_REQUESTED,
				locale -> words.in(locale, "notify.timeCorrection.title"),
				locale -> words.in(locale, "notify.timeCorrection.body", requester),
				locale -> words.in(locale, "notify.timesheet.push"),
				link, LinkScope.NONE, Routing.of(Notification.Type.TIME_CORRECTION_REQUESTED));
	}

	/**
	 * Tells the person who asked for a correction that it was answered. The answer
	 * itself is in the entry's history, not in the message — a push body carries no
	 * readable time or project data (R7).
	 */
	public void notifyTimeCorrectionAnswered(User owner, String answeredBy, String link) {
		if (owner == null) return;
		deliver(Set.of(owner.getId()), Notification.Type.TIME_CORRECTION_ANSWERED,
				locale -> words.in(locale, "notify.timeCorrectionAnswered.title"),
				locale -> words.in(locale, "notify.timeCorrectionAnswered.body", answeredBy),
				locale -> words.in(locale, "notify.timesheet.push"),
				link, LinkScope.NONE, Routing.of(Notification.Type.TIME_CORRECTION_ANSWERED));
	}

	/**
	 * Tells people a colleague offered them a copy of an entry (HIN-95).
	 *
	 * <p>Names the colleague and nothing else: what the entry says is in the invitation, read
	 * by the person it is for, and a push is read by whoever holds the phone (R7).
	 */
	public void notifyTimeEntryShared(Set<String> recipients, String sender) {
		if (recipients == null || recipients.isEmpty()) return;
		deliver(recipients, Notification.Type.TIME_ENTRY_SHARED,
				locale -> words.in(locale, "notify.timeShared.title"),
				locale -> words.in(locale, "notify.timeShared.body", sender),
				locale -> words.in(locale, "notify.timeShare.push"),
				SHARED_ENTRIES_LINK, LinkScope.NONE, Routing.of(Notification.Type.TIME_ENTRY_SHARED));
	}

	/**
	 * Tells the sender a colleague took the copy. A refusal is not reported, to anybody, and
	 * neither is a colleague the sender has blocked since.
	 */
	public void notifyTimeShareAccepted(User sender, User recipient) {
		if (sender == null || !sender.isActive()) return;
		if (blocks.blocks(sender.getId(), recipient.getId())) return;
		deliverGated(sender, Notification.Type.TIME_SHARE_ACCEPTED,
				words.of(sender, "notify.timeShareAccepted.title"),
				words.of(sender, "notify.timeShareAccepted.body", recipient.getDisplayName()),
				words.of(sender, "notify.timeShare.push"), SHARED_ENTRIES_LINK + "?box=sent");
	}

	/** Where a person answers and follows their shared entries. */
	private static final String SHARED_ENTRIES_LINK = "/time/shared";

	/** Tells the administrators somebody asks for days they cannot record yet to be opened. */
	public void notifyTimeBackfillRequested(Set<String> recipients, String requester, String link) {
		if (recipients == null || recipients.isEmpty()) return;
		deliver(recipients, Notification.Type.TIME_BACKFILL_REQUESTED,
				locale -> words.in(locale, "notify.timeBackfillRequest.title"),
				locale -> words.in(locale, "notify.timeBackfillRequest.body", requester),
				locale -> words.in(locale, "notify.timesheet.push"),
				link, LinkScope.NONE, Routing.of(Notification.Type.TIME_BACKFILL_REQUESTED));
	}

	/** Which of a person's own targets a reminder is about. */
	public enum TargetPeriod { DAY, WEEK }

	/** What a project's recorded time is measured against. */
	public enum TimeLimit { BUDGET, ESTIMATES }

	/**
	 * Reminds somebody of the target they set themselves (HIN-92), and nobody else.
	 *
	 * <p>The bell and the mail say how much is missing, because the person opens those. The push
	 * says neither that nor that it is a reminder, only that there is something new in the time
	 * tracking (R7): a lock screen is read by whoever holds the phone. Its type stays the real one,
	 * as for every notice a client routes by, so the push services that carry it (Hinata Connect,
	 * Apple, Google) can see that a reminder was delivered, never what it says; the privacy page
	 * tells operators so. Nothing says why a day counts; a day off is no reminder day.
	 *
	 * <p>Only the latest reminder stays in the bell. Kept, they would add up to a history of the
	 * days somebody fell short, which is the record the reminder job itself never keeps.
	 */
	public void notifyTimeTargetReminder(User person, TargetPeriod period, int recordedMinutes,
			int targetMinutes) {
		if (person == null || !person.isActive()) return;
		Locale locale = words.localeOf(person);
		String key = "notify.timeTarget." + period.name().toLowerCase(Locale.ROOT);
		String title = words.of(person, "notify.timeTarget.title");
		String body = recordedMinutes <= 0
				? words.of(person, key + ".none", hours(locale, targetMinutes))
				: words.of(person, key + ".missing",
						hours(locale, targetMinutes - recordedMinutes), hours(locale, targetMinutes));
		notifications.deleteByUserIdAndType(person.getId(), Notification.Type.TIME_TARGET_REMINDER);
		deliverGated(person, Notification.Type.TIME_TARGET_REMINDER, title, body,
				words.of(person, "notify.time.pushTitle"), words.of(person, "notify.timeTarget.push"), "/time");
	}

	/**
	 * Tells somebody their leave entitlement for a year changed (HIN-116).
	 *
	 * <p>Sent to the person it is about and to nobody else. § 2 Abs. 1 Satz 2 Nr. 8 NachwG puts
	 * the annual leave among the things an employee has to be told, so a keeper raising or
	 * lowering it silently would leave the employer owing a notification the product could have
	 * sent.
	 *
	 * <p>The bell names the type and the days, because it is the person's own entitlement. The
	 * push says only that something changed: the type of an absence is not something to put on a
	 * lock screen in front of whoever is standing there (R7, R11).
	 *
	 * <p>[typeName] is what an operator called the type, or null for one of the built-ins nobody
	 * renamed — then [systemKey] names the translated label. Strings rather than the type itself,
	 * so this package keeps knowing nothing about absence management.
	 */
	public void notifyTimeOffEntitlement(User person, String typeName, String systemKey, int year,
			int milliDays) {
		if (person == null || !person.isActive()) return;
		Locale locale = words.localeOf(person);
		String type = typeName != null && !typeName.isBlank() ? typeName
				: words.in(locale, "timeOff.type." + (systemKey == null ? "other" : systemKey));
		String title = words.of(person, "notify.timeOff.entitlement.title");
		String body = words.in(locale, "notify.timeOff.entitlement.body", type, year,
				words.timeOffDays(locale, milliDays));
		deliverGated(person, Notification.Type.TIME_OFF_ENTITLEMENT_CHANGED, title, body,
				words.of(person, "notify.time.pushTitle"),
				// The balances, where the changed entitlement is shown.
				words.of(person, "notify.timeOff.push"), "/time/absences?scope=balances");
	}

	/**
	 * Tells a person how much of a type's leave is still there and on which day it lapses — the
	 * notice the law asks for before any leave may lapse (HIN-119).
	 *
	 * <p>Locked rather than gated: {@code eventId} does not map it, so no preference silences the
	 * bell, the mail or the push. The person who turned off time-tracking mail did not ask to lose
	 * leave without being told.
	 */
	public void notifyTimeOffExpiry(User person, String typeName, String systemKey, int milliDays,
			java.time.LocalDate expiresOn) {
		if (person == null || !person.isActive()) return;
		Locale locale = words.localeOf(person);
		String type = typeName != null && !typeName.isBlank() ? typeName
				: words.in(locale, "timeOff.type." + (systemKey == null ? "other" : systemKey));
		String title = words.of(person, "notify.timeOff.expiry.title");
		String body = words.in(locale, "notify.timeOff.expiry.body", type, words.timeOffDays(locale, milliDays),
				words.date(locale, expiresOn));
		deliverGated(person, Notification.Type.TIME_OFF_EXPIRY_NOTICE, title, body,
				words.of(person, "notify.time.pushTitle"), words.of(person, "notify.timeOff.expiry.push"),
				"/time/absences?scope=balances");
	}

	/**
	 * Tells a person what the turn of their leave year did: how much was carried into the new one,
	 * how much lapsed, and until when the carried days can be taken (HIN-119).
	 */
	public void notifyTimeOffBalanceSummary(User person, String typeName, String systemKey, int year,
			int carriedMilliDays, int lapsedMilliDays, java.time.LocalDate carriedUntil) {
		if (person == null || !person.isActive()) return;
		Locale locale = words.localeOf(person);
		String type = typeName != null && !typeName.isBlank() ? typeName
				: words.in(locale, "timeOff.type." + (systemKey == null ? "other" : systemKey));
		String title = words.of(person, "notify.timeOff.summary.title");
		String body = lapsedMilliDays > 0
				? words.in(locale, "notify.timeOff.summary.bodyLapsed", type, year,
						words.timeOffDays(locale, carriedMilliDays), words.timeOffDays(locale, lapsedMilliDays),
						words.date(locale, carriedUntil))
				: words.in(locale, "notify.timeOff.summary.body", type, year,
						words.timeOffDays(locale, carriedMilliDays), words.date(locale, carriedUntil));
		deliverGated(person, Notification.Type.TIME_OFF_BALANCE_SUMMARY, title, body,
				words.of(person, "notify.time.pushTitle"), words.of(person, "notify.timeOff.push"),
				"/time/absences?scope=balances");
	}

	/**
	 * Which way a request went, for the one notification that reports a decision.
	 *
	 * <p>Two constants and not three: an automatic approval is its own message (a person who
	 * never waited for anybody should not be told somebody decided), and a cancellation is not a
	 * decision on a request at all.
	 */
	public enum TimeOffEvent {
		APPROVED(Notification.Type.TIME_OFF_APPROVED, "approved"),
		REJECTED(Notification.Type.TIME_OFF_REJECTED, "rejected");

		private final Notification.Type type;
		private final String key;

		TimeOffEvent(Notification.Type type, String key) {
			this.type = type;
			this.key = key;
		}
	}

	/**
	 * Tells whoever may decide a request that one is waiting.
	 *
	 * <p>Names the person and nothing else — not the type, not the span, not the reason. The
	 * inbox has all of that behind a login; a notification is read wherever the recipient happens
	 * to be standing, and "Anna: sick leave" on a lock screen is a health fact handed to whoever
	 * is standing there with them (R7, R11). The same rule {@link #notifyTimesheetSubmitted}
	 * follows, for the same reason.
	 *
	 * <p>The person who asked is never in [recipients]: the caller struck them out when it worked
	 * out who may decide, because it is the caller that knows who acted.
	 */
	public void notifyTimeOffRequested(Set<String> recipients, String person, String link) {
		if (recipients == null || recipients.isEmpty()) return;
		deliver(recipients, Notification.Type.TIME_OFF_REQUESTED,
				locale -> words.in(locale, "notify.timeOffRequest.title"),
				locale -> words.in(locale, "notify.timeOffRequest.body", person),
				locale -> words.in(locale, "notify.timeOff.requestPush"),
				link, LinkScope.NONE, Routing.of(Notification.Type.TIME_OFF_REQUESTED));
	}

	/**
	 * Tells somebody what became of what they asked for.
	 *
	 * <p>The reason for a rejection is on the request and not in here. § 7 Abs. 1 BUrlG makes a
	 * refusal explain itself, and it does — on a screen the person opens, not on one anybody can
	 * read over their shoulder.
	 */
	public void notifyTimeOffDecided(User person, TimeOffEvent event, String link) {
		if (person == null || !person.isActive()) return;
		String title = words.of(person, "notify.timeOff." + event.key + ".title");
		String body = words.of(person, "notify.timeOff." + event.key + ".body");
		deliverGated(person, event.type, title, body,
				words.of(person, "notify.time.pushTitle"),
				words.of(person, "notify.timeOff.requestPush"), link);
	}

	/**
	 * Tells the other people who could have decided a request that somebody did, and who.
	 *
	 * <p>Names the decider and the person, never the type or the reason, for the same lock-screen
	 * reason as {@link #notifyTimeOffRequested}. The caller struck out the decider and the person.
	 */
	public void notifyTimeOffDecidedToOthers(Set<String> others, TimeOffEvent event, String decider,
			String person, String link) {
		if (others == null || others.isEmpty()) return;
		deliver(others, event.type,
				locale -> words.in(locale, "notify.timeOff." + event.key + ".title"),
				locale -> words.in(locale, "notify.timeOff." + event.key + ".theirs", decider, person),
				locale -> words.in(locale, "notify.timeOff.requestPush"),
				link, LinkScope.NONE, Routing.of(event.type));
	}

	/**
	 * Tells somebody their request was granted the moment it arrived.
	 *
	 * <p>Its own message rather than an approval with a different word: Art. 22 DSGVO is about
	 * decisions made without a person in them, and an operator who set a type to approve itself
	 * owes the people using it the plain fact that nobody looked. A yes is a yes either way — this
	 * says which kind it was.
	 */
	public void notifyTimeOffAutoApproved(User person, String link) {
		if (person == null || !person.isActive()) return;
		deliverGated(person, Notification.Type.TIME_OFF_AUTO_APPROVED,
				words.of(person, "notify.timeOffAuto.title"),
				words.of(person, "notify.timeOffAuto.body"),
				words.of(person, "notify.time.pushTitle"),
				words.of(person, "notify.timeOff.requestPush"), link);
	}

	/**
	 * Tells everybody an absence concerned that it is off again.
	 *
	 * <p>Two messages rather than one: the person reads "your absence", everybody else reads whose
	 * it was. One text for both would either tell Anna about Anna in the third person or leave a
	 * lead guessing which of their team is back. Whoever cancelled it is in neither set — the
	 * caller removed them.
	 */
	public void notifyTimeOffCancelled(User person, Set<String> others, String personName, String link,
			String othersLink) {
		if (person != null && person.isActive()) {
			deliverGated(person, Notification.Type.TIME_OFF_CANCELLED,
					words.of(person, "notify.timeOffCancelled.title"),
					words.of(person, "notify.timeOffCancelled.mine"),
					words.of(person, "notify.time.pushTitle"),
					words.of(person, "notify.timeOff.requestPush"), link);
		}
		if (others == null || others.isEmpty()) return;
		deliver(others, Notification.Type.TIME_OFF_CANCELLED,
				locale -> words.in(locale, "notify.timeOffCancelled.title"),
				locale -> words.in(locale, "notify.timeOffCancelled.theirs", personName),
				locale -> words.in(locale, "notify.timeOff.requestPush"),
				othersLink, LinkScope.NONE, Routing.of(Notification.Type.TIME_OFF_CANCELLED));
	}

	/**
	 * Tells the person that approved leave of theirs got shorter, and the deciders that it did.
	 *
	 * <p>§ 9 BUrlG gives back leave somebody spent ill, and the days come back by themselves — but
	 * a plan that changed without anybody asking has to say so, or the first anyone knows of it is
	 * a balance that moved. The person's copy carries the one thing the product cannot do for
	 * them: § 5 EFZG still obliges them to report the sickness to their employer, and this is not
	 * that report.
	 *
	 * <p><b>Nobody else is told why.</b> The deciders read that leave was shortened, never that
	 * somebody was ill — a lead who learned the reason would be learning a health fact through a
	 * side door (R10, R11).
	 */
	public void notifyTimeOffShortened(User person, Set<String> others, String personName, String link,
			String othersLink) {
		if (person != null && person.isActive()) {
			deliverGated(person, Notification.Type.TIME_OFF_SHORTENED,
					words.of(person, "notify.timeOffShortened.title"),
					words.of(person, "notify.timeOffShortened.mine"),
					words.of(person, "notify.time.pushTitle"),
					words.of(person, "notify.timeOff.requestPush"), link);
		}
		if (others == null || others.isEmpty()) return;
		deliver(others, Notification.Type.TIME_OFF_SHORTENED,
				locale -> words.in(locale, "notify.timeOffShortened.title"),
				locale -> words.in(locale, "notify.timeOffShortened.theirs", personName),
				locale -> words.in(locale, "notify.timeOff.requestPush"),
				othersLink, LinkScope.NONE, Routing.of(Notification.Type.TIME_OFF_SHORTENED));
	}

	/**
	 * Tells somebody they were named as a stand-in, and when.
	 *
	 * <p>Informed, never asked: a stand-in who had to confirm would make one person's leave wait
	 * on another person's attention. The dates are the whole point of the message — without them
	 * it says only that something is expected of them at some time.
	 */
	public void notifyTimeOffSubstitute(User stand, String person, LocalDate from, LocalDate to,
			String link) {
		if (stand == null || !stand.isActive()) return;
		Locale locale = words.localeOf(stand);
		deliverGated(stand, Notification.Type.TIME_OFF_SUBSTITUTE_NAMED,
				words.in(locale, "notify.timeOffSubstitute.title"),
				words.in(locale, "notify.timeOffSubstitute.body", person,
						words.date(locale, from), words.date(locale, to)),
				words.in(locale, "notify.time.pushTitle"),
				words.in(locale, "notify.timeOff.requestPush"), link);
	}

	/**
	 * Tells a project's leads that its recorded time reached a threshold of its budget, or of the
	 * sum of its estimates (HIN-92). Names the project and the sums, never who recorded them; the
	 * push names neither.
	 */
	public void notifyTimeBudgetAlert(Set<String> leadIds, String projectId, String projectName,
			TimeLimit limit, int percent, long recordedMinutes, long limitMinutes) {
		if (leadIds == null || leadIds.isEmpty()) return;
		String bodyKey = limit == TimeLimit.ESTIMATES ? "notify.timeBudget.estimates" : "notify.timeBudget.budget";
		deliver(leadIds, Notification.Type.TIME_BUDGET_ALERT,
				locale -> words.in(locale, "notify.timeBudget.title"),
				locale -> words.in(locale, bodyKey,
						projectName, percent, hours(locale, recordedMinutes), hours(locale, limitMinutes)),
				locale -> words.in(locale, "notify.timeBudget.push"),
				projectBudgetLink(projectId), LinkScope.project(projectId), Routing.of(Notification.Type.TIME_BUDGET_ALERT));
	}

	/**
	 * Tells an issue's assignees that the time recorded on it reached a threshold of its estimate
	 * (HIN-92). Names the issue and the sums, never who recorded them.
	 */
	public void notifyTimeEstimateReached(Set<String> assigneeIds, String readableId, String projectId,
			int percent, long recordedMinutes, long estimateMinutes) {
		if (assigneeIds == null || assigneeIds.isEmpty()) return;
		deliver(assigneeIds, Notification.Type.TIME_ESTIMATE_REACHED,
				locale -> words.in(locale, "notify.timeEstimate.title"),
				locale -> words.in(locale, "notify.timeEstimate.body", readableId, percent,
						hours(locale, recordedMinutes), hours(locale, estimateMinutes)),
				locale -> words.in(locale, "notify.timeEstimate.push"),
				"/issues/" + readableId, LinkScope.project(projectId), Routing.of(Notification.Type.TIME_ESTIMATE_REACHED));
	}

	/**
	 * Tells a project's leads that its revenue reached a threshold of its money budget (HIN-155).
	 * Leads only: who may see a project's revenue is billing's rule, and team administrators are not
	 * in it. Names the project and the sums, never a person.
	 */
	public void notifyTimeMoneyAlert(Set<String> leadIds, String projectId, String projectName, int percent,
			long usedCents, long budgetCents, String currency) {
		if (leadIds == null || leadIds.isEmpty()) return;
		deliver(leadIds, Notification.Type.TIME_BUDGET_ALERT,
				locale -> words.in(locale, "notify.timeMoney.title"),
				locale -> words.in(locale, "notify.timeBudget.money",
						projectName, percent, money(locale, usedCents, currency), money(locale, budgetCents, currency)),
				locale -> words.in(locale, "notify.timeMoney.push"),
				projectBudgetLink(projectId), LinkScope.project(projectId), Routing.of(Notification.Type.TIME_BUDGET_ALERT));
	}

	/**
	 * Tells leads that a sprint's time reached a threshold of its budget (HIN-156), linking to its
	 * board. The caller passes only those who may see every project the board spans, since the sum
	 * spans them. Names the sprint and the sums, never a person.
	 */
	public void notifyTimeSprintAlert(Set<String> leadIds, String projectId, String boardId, String sprintName,
			int percent, long recordedMinutes, long budgetMinutes) {
		if (leadIds == null || leadIds.isEmpty()) return;
		deliver(leadIds, Notification.Type.TIME_BUDGET_ALERT,
				locale -> words.in(locale, "notify.timeSprint.title"),
				locale -> words.in(locale, "notify.timeSprint.body",
						sprintName, percent, hours(locale, recordedMinutes), hours(locale, budgetMinutes)),
				locale -> words.in(locale, "notify.timeSprint.push"),
				"/board/" + boardId, LinkScope.project(projectId), Routing.of(Notification.Type.TIME_BUDGET_ALERT));
	}

	/** Cents as an amount in the reader's language, "4.800,00 €". */
	private static String money(Locale locale, long cents, String currency) {
		java.text.NumberFormat format = java.text.NumberFormat.getCurrencyInstance(locale);
		try {
			format.setCurrency(java.util.Currency.getInstance(currency));
		}
		catch (IllegalArgumentException | NullPointerException unknown) {
			// An unknown code keeps the locale's own currency sign rather than failing a notice.
		}
		return format.format(java.math.BigDecimal.valueOf(cents, 2));
	}

	/** Minutes as hours with one decimal in the reader's language, "6,5 h". */
	private String hours(Locale locale, long minutes) {
		return words.in(locale, "notify.time.hours", minutes / 60.0);
	}

	private void deliverOne(User user, Notification.Type type, String title, String body, String link) {
		notifications.save(Notification.builder()
				.userId(user.getId()).type(type).title(title).body(body).link(link).build());
		// In-app notifications keep the relative route; the e-mail button needs an
		// absolute deep link that the native app intercepts as a Universal/App Link.
		mail.sendNotification(user.getEmail(), mail.subjectPrefix() + title, title, body, appLink(link),
				buttonLabel(words.localeOf(user)), localeOf(user), eyebrowKey(type));
		push.sendToUser(user.getId(), title, body, link);
	}

	/**
	 * Single-recipient delivery that respects the user's channel preferences: the
	 * in-app (bell) notification is always recorded, while e-mail and push are
	 * gated by {@code prefs.deliversEmail/Push(eventId(type))}. Used for events the
	 * user can toggle (invites, digest); locked events (security) always deliver.
	 */
	private void deliverGated(User user, Notification.Type type, String title, String body, String link) {
		deliverGated(user, type, title, body, body, link);
	}

	/**
	 * As above, with a push body of its own — see the two-body
	 * {@link #deliver(Set, Notification.Type, L10n, L10n, L10n, String, LinkScope, Routing)}
	 * for why a lock screen gets told less than an inbox.
	 */
	private void deliverGated(User user, Notification.Type type, String title, String body,
			String pushBody, String link) {
		deliverGated(user, type, title, body, title, pushBody, link);
	}

	/** As above, with a push that says less than the bell in its title as well. */
	private void deliverGated(User user, Notification.Type type, String title, String body,
			String pushTitle, String pushBody, String link) {
		deliverGated(user, type, title, body, pushTitle, pushBody, link, null);
	}

	/** As above, with a caption of its own on the mail button; null keeps the default. */
	private void deliverGated(User user, Notification.Type type, String title, String body,
			String pushTitle, String pushBody, String link, String ctaLabel) {
		if (user == null || !user.isActive()) return;
		String eventId = eventId(type);
		Delivery delivery = delivery(user, eventId);
		notifications.save(delivery.mark(Notification.builder()
				.userId(user.getId()).type(type).title(title).body(body).link(link)).build());
		sendOut(user, type, delivery, title, body, pushTitle, pushBody, link, ctaLabel);
	}

	/** Mail and push of a bell already written, as [delivery] allows them now. */
	private void sendOut(User user, Notification.Type type, Delivery delivery, String title, String body,
			String pushTitle, String pushBody, String link, String ctaLabel) {
		if (delivery.email()) {
			mail.sendNotification(user.getEmail(), mail.subjectPrefix() + title, title, body, appLink(link),
					ctaLabel != null ? ctaLabel : buttonLabel(words.localeOf(user)), localeOf(user), eyebrowKey(type));
		}
		if (delivery.push()) {
			push.sendToUser(user.getId(), pushTitle, pushBody, link, Map.of("type", type.name()));
		}
	}

	/**
	 * A notice worded per person, for a module whose sentences depend on the reader (their own
	 * time zone, their own shift). Everybody in [userIds] who cannot see the project, or whose
	 * account is off, is dropped before anything is written: one project read and at most one team
	 * query for the whole set ({@link ProjectReach#whoCanSee}). The rest get the bell, and mail and
	 * push as their preference for the type's event allows, with [link] (which they can follow,
	 * since they see the project).
	 */
	public void notifyEach(Notification.Type type, String projectId, java.util.Collection<String> userIds,
			String link, Function<User, PersonalNotice> text) {
		if (userIds == null) return;
		notifyEachInProject(type, projectId, List.of(new NoticeBatch(userIds, link, text)));
	}

	/** One set of readers of a {@link #notifyEachInProject} call, with its own link and words. */
	public record NoticeBatch(java.util.Collection<String> userIds, String link, Function<User, PersonalNotice> text) {
	}

	/**
	 * As {@link #notifyEach}, for several notices in one project at once (a reminder run: one batch
	 * per shift). Who can see the project is asked once for all of them, the readers are read once,
	 * and every bell goes into one insert; each batch keeps its link and its words.
	 */
	public void notifyEachInProject(Notification.Type type, String projectId, List<NoticeBatch> batches) {
		if (projectId == null || batches == null || batches.isEmpty()) return;
		Set<String> everybody = new java.util.LinkedHashSet<>();
		batches.forEach(batch -> everybody.addAll(batch.userIds()));
		if (everybody.isEmpty()) return;
		Set<String> allowed = reach.whoCanSee(projectId, everybody);
		if (allowed.isEmpty()) return;
		// The readers with only the fields a notice reads; the bells in one insert, then mail and
		// push per person exactly as deliverGated sends them.
		Map<String, User> readers = new HashMap<>();
		for (UserRepository.NoticeReaderView reader : users.findNoticeReadersByIdIn(allowed)) {
			User user = reader.asUser();
			if (user.isActive()) readers.put(user.getId(), user);
		}
		String eventId = eventId(type);
		List<Notification> bells = new java.util.ArrayList<>();
		List<Runnable> outbound = new java.util.ArrayList<>();
		for (NoticeBatch batch : batches) {
			for (String userId : new java.util.LinkedHashSet<>(batch.userIds())) {
				User user = readers.get(userId);
				if (user == null) continue;
				PersonalNotice notice = batch.text().apply(user);
				if (notice == null) continue;
				Delivery delivery = delivery(user, eventId);
				bells.add(delivery.mark(Notification.builder().userId(user.getId()).type(type)
						.title(notice.title()).body(notice.body()).link(batch.link())).build());
				outbound.add(() -> sendOut(user, type, delivery, notice.title(), notice.body(), notice.pushTitle(),
						notice.pushBody(), batch.link(), notice.ctaLabel()));
			}
		}
		if (bells.isEmpty()) return;
		notifications.saveAll(bells);
		outbound.forEach(Runnable::run);
	}
	/**
	 * Notifies every member of the sprint's project(s) that it has started. Gated
	 * by the recipient's {@code sprint} channel preference; the actor who started
	 * it is not notified.
	 */
	public void notifySprintStarted(java.util.Collection<String> recipients, String sprintName,
			String link, User actor) {
		Set<String> ids = new HashSet<>(recipients != null ? recipients : Set.of());
		if (actor != null) ids.remove(actor.getId());
		if (ids.isEmpty()) return;
		deliver(ids, Notification.Type.SPRINT_STARTED,
				locale -> words.in(locale, "notify.sprintStarted.title", sprintName),
				locale -> words.in(locale, "notify.sprintStarted.body", sprintName),
				link);
	}

	/**
	 * One notice for a change made to many issues at once (HIN-129: a deadline set
	 * for a selection). Everybody who follows any of them (assignees, the reporter,
	 * watchers) and still sees its project hears once, with how many of <em>their</em>
	 * issues moved, instead of once per issue. The editor hears nothing.
	 */
	public void notifyIssuesChanged(java.util.Collection<Issue> changed, User editor) {
		notifyIssuesChanged(changed, editor, java.util.Map.of());
	}

	/**
	 * As {@link #notifyIssuesChanged(java.util.Collection, User)}, leaving out for
	 * each person in {@code skip} the issues a bulk change has already told them
	 * about more specifically, such as that the issues are now theirs. Any other
	 * changed issue they follow is still counted.
	 */
	public void notifyIssuesChanged(java.util.Collection<Issue> changed, User editor,
			java.util.Map<String, Set<String>> skip) {
		java.util.Map<String, Integer> countByUser = new java.util.HashMap<>();
		java.util.Map<String, java.util.List<Issue>> byProject = changed.stream()
				.collect(Collectors.groupingBy(Issue::getProjectId));
		byProject.forEach((projectId, list) -> {
			Set<String> followers = new HashSet<>();
			list.forEach(issue -> followers.addAll(followersOf(issue)));
			if (editor != null) followers.remove(editor.getId());
			// One project question for the whole group, and each issue's participants on top.
			Map<String, Set<String>> allowed = issueReach.whoCanSeeEach(projectId, list, followers);
			for (Issue issue : list) {
				for (String userId : followersOf(issue)) {
					if (!allowed.get(issue.getId()).contains(userId)) continue;
					if (skip.getOrDefault(userId, Set.of()).contains(issue.getId())) continue;
					countByUser.merge(userId, 1, Integer::sum);
				}
			}
		});
		String editorName = editor == null ? "" : editor.getDisplayName();
		// One project: its list, for whoever reaches it. Somebody who only follows issues shared
		// with them cannot open that list and is sent to the watched page instead (HIN-136).
		String onlyProject = byProject.size() == 1 ? byProject.keySet().iterator().next() : null;
		Set<String> reachProject = onlyProject == null ? Set.of() : reach.whoCanSee(onlyProject, countByUser.keySet());
		java.util.function.Function<String, String> linkOf = userId -> onlyProject == null ? "/issues"
				: reachProject.contains(userId) ? "/issues?projectId=" + onlyProject : "/watched";
		countByUser.entrySet().stream()
				.collect(Collectors.groupingBy(entry -> java.util.Map.entry(entry.getValue(), linkOf.apply(entry.getKey())),
						Collectors.mapping(java.util.Map.Entry::getKey, Collectors.toSet())))
				.forEach((group, ids) -> deliver(ids, Notification.Type.ISSUE_UPDATED,
						locale -> words.in(locale, "notify.issuesChanged.title", group.getKey()),
						locale -> words.in(locale, "notify.issuesChanged.body", editorName, group.getKey()),
						group.getValue()));
	}

	/**
	 * Tells each person what a bulk change handed them: one notice per person, not
	 * one per issue. A single issue reads like any assignment, with its key and
	 * title and a link to it; several are counted, linking to the list.
	 */
	public void notifyIssuesAssigned(java.util.Map<String, List<Issue>> assignedByUser, User actor) {
		String actorName = actor == null ? "" : actor.getDisplayName();
		assignedByUser.forEach((userId, issues) -> {
			if (issues.isEmpty() || (actor != null && actor.getId().equals(userId))) return;
			if (issues.size() == 1) {
				notifyAssigned(issues.get(0), actor, Set.of(userId));
				return;
			}
			int count = issues.size();
			deliver(Set.of(userId), Notification.Type.ISSUE_ASSIGNED,
					locale -> words.in(locale, "notify.issuesAssigned.title", count),
					locale -> words.in(locale, "notify.issuesAssigned.body", actorName, count),
					"/issues?assignee=" + userId);
		});
	}

	private static Set<String> followersOf(Issue issue) {
		Set<String> ids = new HashSet<>();
		if (issue.getAssigneeIds() != null) ids.addAll(issue.getAssigneeIds());
		if (issue.getReporterId() != null) ids.add(issue.getReporterId());
		if (issue.getWatcherIds() != null) ids.addAll(issue.getWatcherIds());
		ids.remove(null);
		return ids;
	}

	/** As {@link #notifySprintStarted}, for sprint completion. */
	public void notifySprintCompleted(java.util.Collection<String> recipients, String sprintName,
			String link, User actor) {
		Set<String> ids = new HashSet<>(recipients != null ? recipients : Set.of());
		if (actor != null) ids.remove(actor.getId());
		if (ids.isEmpty()) return;
		deliver(ids, Notification.Type.SPRINT_COMPLETED,
				locale -> words.in(locale, "notify.sprintCompleted.title", sprintName),
				locale -> words.in(locale, "notify.sprintCompleted.body", sprintName),
				link);
	}

	/**
	 * Reminds the given recipients (typically the issue's assignees) that an issue
	 * is due soon. Gated by the {@code sprint} channel preference (the "Sprints &
	 * deadlines" setting also covers approaching due dates).
	 */
	public void notifyDueSoon(Issue issue, java.util.Collection<String> recipients) {
		Set<String> ids = new HashSet<>(recipients != null ? recipients : Set.of());
		if (ids.isEmpty()) return;
		deliver(ids, Notification.Type.ISSUE_DUE_SOON,
				locale -> words.in(locale, "notify.dueSoon.title", issue.getReadableId()),
				locale -> words.in(locale, "notify.dueSoon.body", issue.getTitle(),
						issue.getDueDate()),
				issueLink(issue), issue);
	}

	/**
	 * Sends a user their periodic digest. Title/body are pre-composed and localized
	 * by the caller (the digest job). Gated by the {@code digest} channel preference.
	 */
	public void notifyDigest(User user, String title, String body, String link) {
		deliverGated(user, Notification.Type.DIGEST, title, body, link);
	}

	/**
	 * Delivers the weekly summary: an in-app (bell) notice linking to the in-app
	 * Weekly Summary page, and — gated by the {@code digest} channel preference — a
	 * rich templated e-mail ({@code email/weekly-summary}) built from {@code model}
	 * and a push. Mirrors {@link #deliverGated} but swaps the plain inline mail for
	 * the summary template so the e-mail matches the in-app page. The CTA deep link
	 * is injected here so the caller need not know about the gateway relay.
	 */
	public void notifyWeeklySummary(User user, String title, String body,
			java.util.Map<String, Object> model) {
		if (user == null || !user.isActive()) return;
		String link = "/weekly-summary";
		Delivery delivery = delivery(user, eventId(Notification.Type.DIGEST));
		notifications.save(delivery.mark(Notification.builder()
				.userId(user.getId()).type(Notification.Type.DIGEST)
				.title(title).body(body).link(link)).build());
		if (delivery.email()) {
			model.put("ctaLink", appLink(link));
			mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + title, "email/weekly-summary", model);
		}
		if (delivery.push()) {
			push.sendToUser(user.getId(), title, body, link);
		}
	}

	/**
	 * A scheduled time report (HIN-93), computed in the recipient's own scope. The bell and the
	 * mail carry the report's name and numbers — they reach only the recipient. The push says
	 * neither: a lock screen is read by whoever is near the phone, and a report's name can name a
	 * person. No attachment: the mail summarises and links into the app, where the report runs
	 * again for whoever opens it.
	 */
	public void notifyTimeReport(User user, String title, String body, java.util.Map<String, Object> model,
			String link) {
		if (user == null || !user.isActive()) return;
		Delivery delivery = delivery(user, eventId(Notification.Type.TIME_REPORT_SCHEDULED));
		notifications.save(delivery.mark(Notification.builder()
				.userId(user.getId()).type(Notification.Type.TIME_REPORT_SCHEDULED)
				.title(title).body(body).link(link)).build());
		if (delivery.email()) {
			model.put("ctaLink", appLink(link));
			mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + title, "email/time-report", model);
		}
		if (delivery.push()) {
			push.sendToUser(user.getId(), words.of(user, "notify.timeReport.pushTitle"),
					words.of(user, "notify.timeReport.pushBody"), link,
					Map.of("type", Notification.Type.TIME_REPORT_SCHEDULED.name()));
		}
	}

	/**
	 * Security alert (new sign-in, password / e-mail change, 2FA change). Maps to
	 * the locked {@code security} event, so it always reaches the user on every
	 * channel — in-app, e-mail and push. Title/body are pre-localized by the caller.
	 */
	public void notifySecurityAlert(User user, String title, String body) {
		notifySecurityAlert(user, title, body, SECURITY_LINK);
	}

	/**
	 * Security alert that opens a page of its own: a new sign-in leads to the
	 * list of sessions, where the one it is about can be ended.
	 */
	public void notifySecurityAlert(User user, String title, String body, String link) {
		deliverGated(user, Notification.Type.SECURITY_ALERT, title, body, link);
	}

	/** The sign-in and security page of the app's settings, not their index. */
	public static final String SECURITY_LINK = "/settings?section=security";

	/** The signed-in devices, where a sign-in that was not one's own is ended. */
	public static final String SESSIONS_LINK = "/settings?section=sessions";

	private String teamLink(String teamId) {
		return "/teams/" + teamId;
	}

	/** The project's time settings, where its hour and money budgets are set and shown. */
	private static String projectBudgetLink(String projectId) {
		return "/projects/" + projectId + "/settings?section=timeTracking";
	}

	private String projectLink(String projectId) {
		// The project's landing view is its board (there is no bare /projects/:id route).
		return "/projects/" + projectId + "/boards";
	}

	// --- Account lifecycle events ---------------------------------------------
	// These always reach the affected user by e-mail (even once deactivated or
	// deleted), so they bypass the active-user filter used for issue fan-out.

	public void notifyAccountActivated(User user) {
		String title = words.of(user, "notify.accountActivated.title");
		// The account belongs to the organization running this instance, not to us.
		String org = mail.organizationName();
		String body = words.of(user, "notify.accountActivated.body", org);
		persist(user, Notification.Type.ACCOUNT_ACTIVATED, title, body, "/login");
		mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + title, "email/account-activated",
				accountModel(user, signInLink()));
	}

	public void notifyAccountDeactivated(User user) {
		String title = words.of(user, "notify.accountDeactivated.title");
		String org = mail.organizationName();
		String body = words.of(user, "notify.accountDeactivated.body", org);
		persist(user, Notification.Type.ACCOUNT_DEACTIVATED, title, body, null);
		mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + title, "email/account-deactivated",
				accountModel(user, null));
	}

	public void notifyRolesChanged(User user) {
		boolean isAdmin = user.isAdmin();
		String title = words.of(user, "notify.rolesUpdated.title");
		String body = words.of(user,
				isAdmin ? "notify.rolesUpdated.granted" : "notify.rolesUpdated.revoked");
		persist(user, Notification.Type.ACCOUNT_ROLE_CHANGED, title, body, null);
		Map<String, Object> model = accountModel(user, null);
		model.put("isAdmin", isAdmin);
		model.put("roles", roleLabels(user));
		mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + title, "email/account-role-changed", model);
	}

	/**
	 * The words for a role an administrator hands out besides the admin role, and where a
	 * person given it starts. [handedOver] is the one-time hand-over at an update, which
	 * explains the role instead of only announcing it.
	 */
	private record RoleWords(String granted, String handedOver, String revoked, String othersGranted,
			String othersRevoked, String link) {

		static RoleWords of(com.ahmadre.hinata.user.Role role) {
			return switch (role) {
				case ORG_ADMIN -> new RoleWords("notify.orgRole.granted", "notify.orgRole.granted",
						"notify.orgRole.revoked", "notify.orgRole.othersGranted", "notify.orgRole.othersRevoked",
						"/organization");
				case MODERATOR -> new RoleWords("notify.moderatorRole.granted", "notify.moderatorRole.handedOver",
						"notify.moderatorRole.revoked", "notify.moderatorRole.othersGranted",
						"notify.moderatorRole.othersRevoked", "/moderation");
				case ADMIN, MEMBER -> throw new IllegalArgumentException("Not a delegated role: " + role);
			};
		}
	}

	/**
	 * Tells somebody they were given, or lost, an organisation or moderation role. In-app and
	 * push only: the role changes what they may do, not how they sign in.
	 *
	 * @param handedOver the one-time hand-over at an update rather than a person's decision
	 */
	public void notifyRoleChanged(User user, com.ahmadre.hinata.user.Role role, boolean handedOver) {
		RoleWords roleWords = RoleWords.of(role);
		boolean holds = user.getRoles() != null && user.getRoles().contains(role);
		String title = words.of(user, "notify.rolesUpdated.title");
		String body = words.of(user, !holds ? roleWords.revoked()
				: handedOver ? roleWords.handedOver() : roleWords.granted());
		persist(user, Notification.Type.ACCOUNT_ROLE_CHANGED, title, body, holds ? roleWords.link() : null);
	}

	/**
	 * Notices about no project (HIN-170), one per person in [people] and worded for each, behind
	 * [type]'s preference. The bell always records. Mail and push go out at most once per [quiet]
	 * and person for this type: twenty reports in a minute are one ping, and the bell lists all
	 * twenty. A null [quiet] sends every one.
	 */
	public void notifyPeople(Notification.Type type, java.util.Collection<User> people, String link,
			Function<User, PersonalNotice> wording, java.time.Duration quiet) {
		java.time.Instant since = quiet == null ? null : java.time.Instant.now().minus(quiet);
		for (User user : people) {
			if (user == null || !user.isActive()) continue;
			PersonalNotice notice = wording.apply(user);
			boolean recent = since != null
					&& notifications.existsByUserIdAndTypeAndSentOutTrueAndCreatedAtAfter(user.getId(), type, since);
			Delivery delivery = delivery(user, eventId(type));
			notifications.save(delivery.mark(Notification.builder()
					.userId(user.getId()).type(type).title(notice.title()).body(notice.body()).link(link)
					.sentOut(recent ? null : Boolean.TRUE)).build());
			if (!recent) {
				sendOut(user, type, delivery, notice.title(), notice.body(), notice.pushTitle(), notice.pushBody(),
						link, notice.ctaLabel());
			}
		}
	}

	/** The mail of a {@link #deliverNotice} notice: its own template, and where a reply goes. */
	public record NoticeMail(String template, Map<String, Object> model, String replyTo) {
	}

	/**
	 * A notice the person is owed whatever their account and their settings say (HIN-171): the
	 * statement of reasons for a moderation decision and its changes (DSA Art. 17). The bell and
	 * the mail always, also for an account that is off, which is who needs the mail most; the
	 * push, generic, only to an account that can sign in. Not {@code deliverGated}, which skips
	 * inactive accounts.
	 */
	public void deliverNotice(User user, Notification.Type type, String link, PersonalNotice notice, NoticeMail letter) {
		notifications.save(Notification.builder().userId(user.getId()).type(type).title(notice.title())
				.body(notice.body()).link(link).build());
		Map<String, Object> model = new HashMap<>(letter.model());
		model.putIfAbsent("locale", localeOf(user));
		model.putIfAbsent("ctaLink", user.isActive() ? appLink(link) : null);
		mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + notice.title(), letter.template(), model,
				letter.replyTo());
		if (user.isActive()) {
			push.sendToUser(user.getId(), notice.pushTitle(), notice.pushBody(), link, Map.of("type", type.name()));
		}
	}

	/**
	 * A mail to an address with no account behind it, in [locale]: the instance's contact, when
	 * nobody with an account is left to tell (HIN-170). Carries no content, only the two texts.
	 */
	public void mailAddress(String to, Locale locale, String titleKey, String bodyKey) {
		mailWorded(to, locale, words.in(locale, titleKey), words.in(locale, bodyKey));
	}

	/** As {@link #mailAddress}, with [title] and [body] worded by the caller already. */
	public void mailWorded(String to, Locale locale, String title, String body) {
		mail.sendNotification(to, mail.subjectPrefix() + title, title, body, null, buttonLabel(locale),
				locale.getLanguage(), null);
	}

	/**
	 * A quiet note in the bell and nowhere else: news about the product that nobody
	 * needs a mail or a push for.
	 */
	public void noteInBell(java.util.Collection<User> people, String titleKey, String bodyKey, String link) {
		List<Notification> notes = people.stream().filter(user -> user != null && user.isActive())
				.map(user -> Notification.builder().userId(user.getId()).type(Notification.Type.SYSTEM)
						.title(words.of(user, titleKey)).body(words.of(user, bodyKey)).link(link).build())
				.toList();
		if (!notes.isEmpty()) {
			notifications.saveAll(notes);
		}
	}

	/** Who among [userIds] already has a bell note linking to [link]. */
	public Set<String> alreadyNoted(java.util.Collection<String> userIds, String link) {
		return notifications.findByUserIdInAndLink(userIds, link).stream()
				.map(Notification::getUserId).collect(Collectors.toSet());
	}

	/**
	 * Tells the people holding [role] that somebody joined or left it. In-app and push; the
	 * person concerned is told separately, and never twice.
	 */
	public void notifyHoldersOfRoleChange(com.ahmadre.hinata.user.Role role, java.util.Collection<User> holders,
			User changed) {
		RoleWords roleWords = RoleWords.of(role);
		boolean joined = changed.getRoles() != null && changed.getRoles().contains(role);
		for (User holder : holders) {
			if (holder == null || holder.getId().equals(changed.getId())) continue;
			String title = words.of(holder, "notify.rolesUpdated.title");
			String body = words.of(holder, joined ? roleWords.othersGranted() : roleWords.othersRevoked(),
					changed.getDisplayName());
			persist(holder, Notification.Type.ACCOUNT_ROLE_CHANGED, title, body, null);
		}
	}

	/**
	 * An administrator changed this person's sign-in address. The mail goes to the
	 * <em>old</em> address, which is still theirs: if they did not ask for it, that
	 * is where they would notice.
	 */
	public void notifyEmailChangedByAdmin(User user, String previousEmail) {
		String title = words.of(user, "notify.emailChangedByAdmin.title");
		String body = words.of(user, "notify.emailChangedByAdmin.body", user.getEmail());
		persist(user, Notification.Type.SECURITY_ALERT, title, body, SECURITY_LINK);
		if (previousEmail != null && !previousEmail.isBlank()) {
			mail.sendNotification(previousEmail, mail.subjectPrefix() + title, title, body, appLink(SECURITY_LINK),
					buttonLabel(words.localeOf(user)), localeOf(user), eyebrowKey(Notification.Type.SECURITY_ALERT));
		}
	}

	/**
	 * Must be invoked <em>before</em> the user document is removed. No in-app
	 * notification is persisted because the account (and its notifications) are
	 * about to be deleted; the mail is dispatched asynchronously from captured
	 * values.
	 */
	public void notifyAccountDeleted(User user) {
		String title = words.of(user, "notify.accountDeleted.title");
		mail.sendTemplate(user.getEmail(), mail.subjectPrefix() + title, "email/account-deleted",
				accountModel(user, null));
	}

	/**
	 * In-app (bell) notice to each admin that a verified self-registration is
	 * waiting for approval. The templated approval e-mail is sent separately by
	 * {@code AuthMailService}, so this only persists the in-app notification (+push).
	 */
	public void notifyAdminsPendingApproval(java.util.Collection<User> admins, User newUser) {
		for (User admin : admins) {
			if (admin == null) continue;
			String title = words.of(admin, "notify.pendingApproval.title");
			String body = words.of(admin, "notify.pendingApproval.body",
					newUser.getDisplayName(), newUser.getEmail());
			persist(admin, Notification.Type.SYSTEM, title, body,
					"/admin/users?user=" + newUser.getId());
		}
	}

	private void persist(User user, Notification.Type type, String title, String body, String link) {
		notifications.save(Notification.builder()
				.userId(user.getId()).type(type).title(title).body(body).link(link).build());
		push.sendToUser(user.getId(), title, body, link);
	}

	private Map<String, Object> accountModel(User user, String ctaLink) {
		Map<String, Object> model = new HashMap<>();
		model.put("displayName", user.getDisplayName());
		model.put("locale", words.localeOf(user).getLanguage());
		model.put("ctaLink", ctaLink);
		return model;
	}


	private String localeOf(User user) {
		return words.localeOf(user).getLanguage();
	}

	/**
	 * The message key for the notification's eyebrow label, so the mail can say
	 * "Assigned to you" or "You were mentioned" above the headline. Falls back to
	 * the neutral label in the template if the key is missing from the bundle.
	 */
	private String eyebrowKey(Notification.Type type) {
		return type != null ? "email.eyebrow." + type.name() : null;
	}

	private String roleLabels(User user) {
		String member = words.of(user, "notify.role.member");
		return user.getRoles().stream()
				.sorted()
				.map(role -> switch (role) {
					case ADMIN -> "Administrator";
					case ORG_ADMIN -> words.of(user, "notify.role.orgAdmin");
					case MODERATOR -> words.of(user, "notify.role.moderator");
					case MEMBER -> member;
				})
				.collect(Collectors.joining(", "));
	}

	private String signInLink() {
		return appLink("/login");
	}

	/**
	 * Absolute deep link for a mail CTA, routed through Hinata Connect so the
	 * native app intercepts it as a Universal/App Link on any platform (the
	 * server's own {@code webBaseUrl} is never registered as one — self-hosters
	 * can pick any domain). Falls back to a plain web link if the gateway is
	 * unreachable. {@code null} when there's no in-app destination to link to.
	 */
	private String appLink(String link) {
		if (link == null || link.isBlank()) return null;
		return gateway.relayLink(link, null);
	}

	/**
	 * Who hears about a change to an issue, split by <em>why</em>.
	 *
	 * <p>{@code stakeholders} are the assignees and the reporter — people the
	 * issue was handed to or who raised it. {@code watchers} are the people who
	 * subscribed themselves. The split matters twice over: it decides which
	 * preference toggle gates each recipient, and only the watcher half is
	 * filtered for access.
	 */
	private record Audience(Set<String> watchers, Set<String> stakeholders) {
	}

	/**
	 * Splits the issue's audience and — for the subscribed half only — drops
	 * anyone who can no longer see the project.
	 *
	 * <p>Watching grants nothing, so a watcher who loses project access must stop
	 * hearing about the issue; this is the check that guarantees it, because a
	 * subscription can outlive the access that allowed it (a removed member, a
	 * revoked team grant) and the cleanup that prunes those lists is best-effort
	 * hygiene, not a promise.
	 *
	 * <p>Assignees and the reporter stay unfiltered on purpose (see
	 * {@link #linkFor}): an e-mail-ingested ticket is attributed to its sender's
	 * account whether or not they belong to the project, and they must still hear
	 * that their own request moved. They get the notice without a working link,
	 * never silence.
	 *
	 * <p>The filter is one bulk question about one project rather than a
	 * {@code canSee} per watcher — a hundred-watcher issue would otherwise re-read
	 * the project and re-query the teams a hundred times per event.
	 */
	private Audience audienceFor(Issue issue, User exclude) {
		Set<String> stakeholders = new HashSet<>();
		if (issue.getAssigneeIds() != null) stakeholders.addAll(issue.getAssigneeIds());
		if (issue.getReporterId() != null) stakeholders.add(issue.getReporterId());
		Set<String> watchers = new HashSet<>(
				issue.getWatcherIds() != null ? issue.getWatcherIds() : Set.of());
		// Someone who is both counts as a stakeholder: the stronger relationship
		// wins, so an assignee who also subscribed keeps the immediate mail their
		// assignment earns them rather than being quietly moved into the digest.
		watchers.removeAll(stakeholders);
		if (!watchers.isEmpty()) {
			watchers = new HashSet<>(issueReach.whoCanSee(issue, watchers));
		}
		if (exclude != null) {
			stakeholders.remove(exclude.getId());
			watchers.remove(exclude.getId());
		}
		return new Audience(watchers, stakeholders);
	}

	/** Everyone {@link #audienceFor} found, for the notices that treat them alike. */
	private Set<String> watchersWithout(Issue issue, User exclude) {
		Audience audience = audienceFor(issue, exclude);
		Set<String> recipients = new HashSet<>(audience.stakeholders());
		recipients.addAll(audience.watchers());
		return recipients;
	}

	/**
	 * Fan-out to a set of recipients, localizing the title/body <em>per recipient</em>
	 * from their persisted {@code User.locale} (watchers of one issue may each read a
	 * different language). {@code title}/{@code body} receive {@code true} for German.
	 *
	 * <p>For a link that only some recipients can follow, use
	 * {@link #deliver(Set, Notification.Type, L10n, L10n, String, Issue)}.
	 */
	private void deliver(Set<String> userIds, Notification.Type type, L10n title, L10n body,
			String link) {
		deliver(userIds, type, title, body, link, LinkScope.NONE, Routing.of(type));
	}

	/**
	 * As {@link #deliver(Set, Notification.Type, L10n, L10n, String)}, for a link to one
	 * issue: the issue's own rule ({@link IssueReach}) decides, per recipient, whether the
	 * link is theirs to follow (see {@link #linkFor}), so somebody the issue is shared with
	 * gets it although its project is not theirs.
	 */
	private void deliver(Set<String> userIds, Notification.Type type, L10n title, L10n body,
			String link, Issue linkIssue) {
		deliver(userIds, type, title, body, link, LinkScope.issue(linkIssue), Routing.of(type));
	}

	/**
	 * Whose access decides whether a recipient gets a notice's link: nobody's (a personal page
	 * everyone reaches), a project's, or one issue's. {@code followers} is the answer already
	 * worked out by a caller that filtered its recipients by the same rule, so it is not asked
	 * twice.
	 */
	private record LinkScope(String projectId, Issue issue, Set<String> followers) {

		static final LinkScope NONE = new LinkScope(null, null, null);

		static LinkScope project(String projectId) {
			return new LinkScope(projectId, null, null);
		}

		static LinkScope issue(Issue issue) {
			return new LinkScope(null, issue, null);
		}

		/** Everyone in {@code followers} may follow the issue link; nobody else is asked about. */
		static LinkScope issueKnown(Issue issue, Set<String> followers) {
			return new LinkScope(null, issue, followers);
		}

		boolean open() {
			return projectId == null && issue == null;
		}
	}

	/**
	 * As above, with the two per-recipient decisions the plain fan-out cannot
	 * make: which preference event gates this particular recipient, and whether
	 * their e-mail is bundled instead of sent now (see {@link Routing}).
	 */
	private void deliver(Set<String> userIds, Notification.Type type, L10n title, L10n body,
			String link, LinkScope scope, Routing routing) {
		deliver(userIds, type, title, body, body, link, scope, routing);
	}

	/**
	 * As above, with a push body of its own.
	 *
	 * <p>One notification, two audiences for its text. The bell and the e-mail are
	 * read by the person who opened them; a push notification is read by whoever
	 * is standing in front of the phone, on a lock screen, without being asked. R7
	 * of the epic rules out putting somebody's working time there, so the time
	 * notifications say that something is waiting and leave what it is to the app.
	 * Passing the same lambda twice is what every other caller does, and means the
	 * split costs nothing where it is not wanted.
	 */
	private void deliver(Set<String> userIds, Notification.Type type, L10n title, L10n body,
			L10n pushBody, String link, LinkScope scope, Routing routing) {
		// Who may follow the link, asked once for the whole set. The per-recipient
		// question costs a project read and, for anyone who is not a direct member,
		// a team query — so on a busy issue it re-asks the very thing the bulk
		// primitive exists to answer, once per watcher, on every single edit.
		Set<String> canFollowLink = link == null || scope.open() ? Set.of()
				: scope.followers() != null ? scope.followers()
				: scope.issue() != null ? issueReach.whoCanSee(scope.issue(), userIds)
				: reach.whoCanSee(scope.projectId(), userIds);
		// Composed once per language rather than once per recipient. A hundred
		// watchers of one issue read two or three languages between them, and every
		// title and body here is at least a MessageSource lookup and at most a change
		// list that costs a read per value. Two maps rather than one keyed pair: a
		// body lambda may itself memoise (notifyUpdated's does), and computeIfAbsent
		// re-entered on the SAME map throws.
		Map<Locale, String> titles = new HashMap<>();
		Map<Locale, String> bodies = new HashMap<>();
		Map<Locale, String> pushBodies = new HashMap<>();
		// One read for the whole audience rather than one per recipient: an absence request goes to
		// every administrator, and a sick report tells the deciders of every leave it shortened, so
		// this loop runs tens of times for a single click.
		List<String> wanted = userIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
		if (wanted.isEmpty()) {
			return;
		}
		for (User user : users.findAllById(wanted)) {
			if (!user.isActive()) {
				continue;
			}
			Locale locale = words.localeOf(user);
			String t = titles.computeIfAbsent(locale, title::of);
			String b = bodies.computeIfAbsent(locale, body::of);
			String userLink = linkFor(user, link, scope, canFollowLink);
			String eventId = routing.eventFor().apply(user.getId());
			// The in-app (bell) notification is always recorded; e-mail and push
			// are gated by the recipient's per-event channel preferences.
			Delivery delivery = delivery(user, eventId);
			notifications.save(delivery.mark(Notification.builder()
					.userId(user.getId()).type(type).title(t).body(b).link(userLink)
					.sourceId(routing.sourceId())).build());
			// In-app notifications keep the relative route; the e-mail button gets
			// an absolute deep link that the native app intercepts as a
			// Universal/App Link, straight to the issue. A held mail is not handed to
			// the change digest either: the summary at the window's start lists it.
			if (delivery.email() && !routing.emailSink().takeOver(user)) {
				mail.sendNotification(user.getEmail(), mail.subjectPrefix() + t, t, b, appLink(userLink),
						buttonLabel(locale), localeOf(user), eyebrowKey(type),
						routing.changeLines().apply(locale));
			}
			if (delivery.push()) {
				push.sendToUser(user.getId(), t,
						pushBodies.computeIfAbsent(locale, pushBody::of), userLink,
						Map.of("type", type.name()));
			}
		}
	}

	/**
	 * Per-recipient delivery routing for one fan-out.
	 *
	 * <p>{@code eventId} answers which preference toggle governs this recipient —
	 * the same notification can reach two people for two different reasons (a
	 * watcher and an assignee), and honesty demands each be switchable by the
	 * reason they actually have. {@code emailSink} answers where their e-mail goes
	 * instead of the mail server, which keeps the bundling decision here rather
	 * than duplicating the whole fan-out for one type. {@code changeLines} is the
	 * before/after diff the mail paints under its body copy, in the recipient's
	 * language — {@code null} for the notices that have no diff to show, which is
	 * all of them but an issue update.
	 */
	private record Routing(Function<String, String> eventFor, EmailSink emailSink,
			Function<Locale, List<IssueChangeRenderer.Line>> changeLines, String sourceId) {

		/** The ordinary case: one event for everyone, every mail sent at once, and
		 *  no diff — the body copy is the whole message. */
		static Routing of(Notification.Type type) {
			String fixed = NotificationService.eventId(type);
			return new Routing(userId -> fixed, EmailSink.NONE, locale -> null, null);
		}

		/**
		 * The comment or issue whose words the notice copies, recorded on it so the copy can be
		 * scrubbed when that content is removed or deleted (HIN-169).
		 */
		Routing from(String source) {
			return new Routing(eventFor, emailSink, changeLines, source);
		}
	}

	/**
	 * Somewhere a recipient's e-mail can be handed to instead of being sent now.
	 *
	 * <p>Deliberately <em>not</em> a {@code Predicate}: taking a mail over
	 * <strong>writes to the database</strong> — it upserts the change into that
	 * recipient's open digest bundle. {@code Predicate.test} is side-effect free
	 * by universal convention, so as one it read like a question and answered like
	 * a command: reordering the {@code &&} for readability, logging the answer, or
	 * wrapping the fan-out in a dry run would each have doubled or invented queue
	 * writes without looking like a behaviour change at all.
	 */
	@FunctionalInterface
	private interface EmailSink {

		/** Nobody takes anything over — every mail is sent at the moment of the change. */
		EmailSink NONE = recipient -> false;

		/**
		 * Offers this recipient's mail to the sink. <strong>Writes.</strong> Call it
		 * exactly once per recipient, and only where the mail would otherwise be
		 * sent.
		 *
		 * @return {@code true} when the mail has been persisted to the digest queue
		 *         and must therefore not be sent now
		 */
		boolean takeOver(User recipient);
	}

	/**
	 * The link this recipient can actually follow — {@code null} when they cannot see
	 * the project it points into. {@code canFollowLink} is that answer for the whole
	 * fan-out, resolved once by {@link #deliver}, so this is a set lookup.
	 *
	 * <p>Who reaches here <em>without</em> access is a short and deliberate list:
	 * the assignees and the reporter. An e-mail-ingested ticket is attributed to
	 * the sender's account whether or not they belong to the project, and they must
	 * still hear that their own request moved — so the notice goes out either way
	 * and only the CTA is dropped, because the e-mail button, the push deep link
	 * and the bell entry would all land on a 403. Both delivery layers already
	 * render nothing for a null link (no button in the mail, no {@code data.link}
	 * in the push), and the app simply doesn't navigate.
	 *
	 * <p>Watchers are <em>not</em> on that list, and this method is not what stops
	 * them: {@link #audienceFor} removes every watcher who cannot see the issue
	 * ({@link IssueReach}) before delivery begins. A watcher arriving here therefore always has access.
	 * That split is load-bearing — dropping the filter upstream on the assumption
	 * that this one covers it would turn a missing CTA into a leaked issue title.
	 */
	private String linkFor(User user, String link, LinkScope scope, Set<String> canFollowLink) {
		if (link == null || scope.open()) return link;
		return canFollowLink.contains(user.getId()) ? link : null;
	}

	/** Produces a string in the recipient's language. */
	@FunctionalInterface
	private interface L10n {
		String of(Locale locale);
	}

	/**
	 * Localized label for the e-mail call-to-action button. Names the thing being
	 * opened rather than the product doing the opening — the recipient is going to
	 * their own tracker.
	 */
	private String buttonLabel(Locale locale) {
		return words.in(locale, "notify.cta.openIssue");
	}

	/**
	 * What a delivery sends now, and what it leaves waiting for the person's notification
	 * window (HIN-131). The locked event never waits.
	 */
	private record Delivery(boolean email, boolean push, boolean holdEmail, boolean holdPush) {

		Notification.NotificationBuilder mark(Notification.NotificationBuilder builder) {
			return builder.held(holdEmail || holdPush).heldEmail(holdEmail).heldPush(holdPush);
		}
	}

	private Delivery delivery(User user, String eventId) {
		NotificationDays.Gate gate = days.gate(user);
		NotificationPreferences prefs = gate.prefs();
		boolean email = prefs.deliversEmail(eventId);
		boolean push = prefs.deliversPush(eventId);
		if (gate.open() || NotificationPreferences.LOCKED.equals(eventId)) {
			return new Delivery(email, push, false, false);
		}
		return new Delivery(false, false, email, push);
	}

	/**
	 * Maps a notification type to its preference event id (see
	 * {@link NotificationPreferences#EVENTS}). Transactional account/team/system
	 * events map to the locked {@code security} event, so they always deliver.
	 *
	 * <p>This is the default per type. {@code ISSUE_UPDATED} is the one type whose
	 * event depends on the recipient rather than only on the type — a watcher's
	 * copy is gated by {@code watching}, an assignee's or the reporter's by
	 * {@code status} — which {@link #notifyUpdated} decides through its
	 * {@link Routing}. Every type must appear here or fall into {@code default},
	 * where it becomes locked-on and the user can never switch it off.
	 */
	static String eventId(Notification.Type type) {
		return switch (type) {
			case MENTION, COMMENT_REPLY -> "mentions";
			// Being handed an issue to follow is told like being handed one to do.
			case ISSUE_ASSIGNED, ISSUE_SHARED -> "assigned";
			case ISSUE_COMMENTED -> "comments";
			case ISSUE_UPDATED -> "status";
			case ISSUE_INGESTED -> "ingest";
			case ISSUE_DUE_SOON, SPRINT_STARTED, SPRINT_COMPLETED -> "sprint";
			case TEAM_ADDED, PROJECT_ADDED -> "invites";
			case DIGEST -> "digest";
			case TIME_TIMER_AUTO_STOPPED, TIMESHEET_SUBMITTED, TIMESHEET_APPROVED,
					TIMESHEET_REJECTED, TIMESHEET_REOPENED, TIME_CORRECTION_REQUESTED,
					TIME_CORRECTION_ANSWERED, TIME_BACKFILL_REQUESTED, TIME_TARGET_REMINDER,
					TIME_BUDGET_ALERT, TIME_ESTIMATE_REACHED, TIME_OFF_ENTITLEMENT_CHANGED,
					TIME_OFF_REQUESTED, TIME_OFF_APPROVED, TIME_OFF_REJECTED, TIME_OFF_AUTO_APPROVED,
					TIME_OFF_CANCELLED, TIME_OFF_SHORTENED, TIME_OFF_SUBSTITUTE_NAMED,
					TIME_REPORT_SCHEDULED, TIME_OFF_BALANCE_SUMMARY, TIME_ENTRY_SHARED,
					TIME_SHARE_ACCEPTED -> "time";
			case SHIFT_ASSIGNED, SHIFT_RELEASED, SHIFT_REMINDER, SHIFT_EVENT_CHANGED, SHIFT_CHANGED,
					SHIFT_HELPER_DECLINED, SHIFT_SERIES_CHANGED, SHIFT_PROMOTED, SHIFT_WAITLIST_SKIPPED,
					SHIFT_WAITLIST_EXPIRED -> NotificationPreferences.SHIFTS;
			case MODERATION_CASE_OPENED, MODERATION_CASE_OVERDUE, MODERATION_CONFIRM_REQUESTED,
					MODERATION_TEAM_NOTE, MODERATION_APPEAL_FILED -> NotificationPreferences.MODERATION;
			// MODERATION_ADMIN_ALERT goes to admins, who have no moderation switch; the outcome of a
			// report and the statement of reasons are owed by law (DSA Art. 16(5), 17): all locked.
			// TIME_OFF_EXPIRY_NOTICE is deliberately absent and therefore locked: it is the notice
			// without which no leave lapses (BAG 19.02.2019 – 9 AZR 541/15), and a preference that
			// switched it off would switch off the protection it gives the person.
			default -> NotificationPreferences.LOCKED;
		};
	}

	private String issueLink(Issue issue) {
		return "/issues/" + issue.getReadableId();
	}

	/**
	 * Deep link to a specific comment within its issue — the app's router honours
	 * {@code ?comment=<id>} and scrolls to (and highlights) that comment.
	 */
	private String commentLink(Issue issue, String commentId) {
		return (commentId == null || commentId.isBlank())
				? issueLink(issue)
				: issueLink(issue) + "?comment=" + commentId;
	}
}
