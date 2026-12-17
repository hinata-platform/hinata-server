package com.ahmadre.hinata.audit;

import static com.ahmadre.hinata.audit.AuditCategory.*;
import static com.ahmadre.hinata.audit.AuditSeverity.*;

/**
 * The catalogue of security-relevant events Hinata can record. Each constant
 * carries its {@link AuditCategory} and a default {@link AuditSeverity}, plus a
 * {@code defaultEnabled} flag that seeds the per-event toggle the first time an
 * admin opens the audit settings.
 *
 * <p>The enum <em>name</em> is the stable wire key used both in the persisted
 * {@code audit_log} documents and in the {@code audit.events} settings map, so
 * renaming a constant is a breaking change — add a new one instead.
 */
public enum AuditAction {

	// --- Authentication ------------------------------------------------------
	LOGIN_SUCCESS(AUTHENTICATION, INFO, true),
	LOGIN_FAILURE(AUTHENTICATION, WARNING, true),
	LOGIN_BLOCKED(AUTHENTICATION, WARNING, true),
	MFA_FAILURE(AUTHENTICATION, WARNING, true),
	SSO_LOGIN(AUTHENTICATION, INFO, true),
	SSO_LINKED(AUTHENTICATION, NOTICE, true),
	// HP-24: sign-in with Apple or Google, an account bound to or freed from one, and a refusal.
	SOCIAL_SIGN_IN(AUTHENTICATION, INFO, true),
	SOCIAL_LINKED(AUTHENTICATION, NOTICE, true),
	SOCIAL_UNLINKED(AUTHENTICATION, NOTICE, true),
	SOCIAL_REFUSED(AUTHENTICATION, WARNING, true),
	// Apple could not be told to forget an account's grant; the grant is dropped all the same.
	SOCIAL_REVOKE_FAILED(AUTHENTICATION, WARNING, true),
	SESSION_REVOKED(AUTHENTICATION, NOTICE, true),

	// --- Account (self-service) ---------------------------------------------
	USER_REGISTERED(ACCOUNT, INFO, true),
	EMAIL_VERIFIED(ACCOUNT, NOTICE, true),
	PASSWORD_CHANGED(ACCOUNT, NOTICE, true),
	PASSWORD_RESET_REQUESTED(ACCOUNT, NOTICE, true),
	PASSWORD_RESET_COMPLETED(ACCOUNT, NOTICE, true),
	EMAIL_CHANGE_REQUESTED(ACCOUNT, NOTICE, true),
	// HP-69: an address change whose confirmation did not hold.
	EMAIL_CHANGE_REFUSED(ACCOUNT, WARNING, true),
	EMAIL_CHANGED(ACCOUNT, NOTICE, true),
	TWO_FACTOR_ENABLED(ACCOUNT, NOTICE, true),
	TWO_FACTOR_DISABLED(ACCOUNT, WARNING, true),
	RECOVERY_CODES_REGENERATED(ACCOUNT, NOTICE, true),
	ACCOUNT_DELETED(ACCOUNT, WARNING, true),

	// --- Administration (admin acting on other users) ------------------------
	USER_INVITED(ADMINISTRATION, INFO, true),
	USER_CREATED(ADMINISTRATION, NOTICE, true),
	USER_ROLE_CHANGED(ADMINISTRATION, WARNING, true),
	USER_ACTIVATED(ADMINISTRATION, NOTICE, true),
	USER_APPROVED(ADMINISTRATION, NOTICE, true),
	USER_DEACTIVATED(ADMINISTRATION, WARNING, true),
	// HIN-172: a suspension decided in a moderation case, lifted, and ended by itself. With the
	// person and the end only, never the case: the feed must not tie a person to an allegation.
	USER_SUSPENDED(ADMINISTRATION, WARNING, true),
	USER_SUSPENSION_LIFTED(ADMINISTRATION, NOTICE, true),
	USER_SUSPENSION_ENDED(ADMINISTRATION, INFO, true),
	USER_DELETED(ADMINISTRATION, WARNING, true),
	USER_PASSWORD_RESET_SENT(ADMINISTRATION, NOTICE, true),
	// An administrator changing somebody else's sign-in address (HIN-129). With a reset
	// sent to the new address it is a way into that person's account, so it is recorded
	// with both addresses and cannot be switched off.
	USER_EMAIL_CHANGED(ADMINISTRATION, WARNING, true),
	USER_SESSIONS_REVOKED(ADMINISTRATION, NOTICE, true),
	USER_SSO_LINK_REMOVED(ADMINISTRATION, WARNING, true),

	// --- Configuration -------------------------------------------------------
	SETTINGS_CHANGED(CONFIGURATION, WARNING, true),
	CONNECT_ENROLLED(CONFIGURATION, NOTICE, true),
	CONNECT_HANDSHAKE_STARTED(CONFIGURATION, INFO, true),
	CONNECT_DISCONNECTED(CONFIGURATION, WARNING, true),

	// --- Data / privacy ------------------------------------------------------
	DATA_EXPORT_REQUESTED(DATA, NOTICE, true),
	ISSUE_DELETED(DATA, WARNING, true),
	ISSUE_ARCHIVED(DATA, INFO, true),
	ISSUE_UNARCHIVED(DATA, INFO, true),
	ISSUE_MOVED(DATA, NOTICE, true),
	ISSUE_CLONED(DATA, INFO, true),
	ISSUE_EXPORTED(DATA, INFO, true),
	// A time report taken out of the platform as a file (HIN-93): the format, a hash of the
	// filter and how many rows left. A file holds other people's working time wherever the
	// reader's scope reaches that far, and a copy outside the platform is out of its control.
	TIME_REPORT_EXPORTED(DATA, INFO, true),
	// Entries written from a CSV file. Always for an import on somebody else's behalf, which only
	// an administrator may do; an import of one's own entries is the ordinary use of the feature.
	/** A person subscribed to one of their own calendars (HIN-94); the host only, never the address. */
	TIME_CALENDAR_SUBSCRIPTION_CREATED(DATA, INFO, true),
	TIME_CALENDAR_SUBSCRIPTION_DELETED(DATA, INFO, true),
	TIME_ENTRIES_IMPORTED(DATA, NOTICE, true),
	// An entry offered to colleagues as a copy (HIN-95), the copy taken, the offer taken back.
	// Between two people, so not the ordinary use of one's own record that TIME_ENTRY_CREATED is;
	// the records name who and which entry, never its content.
	TIME_ENTRY_SHARED(DATA, INFO, true),
	TIME_SHARE_ACCEPTED(DATA, INFO, true),
	TIME_SHARE_REVOKED(DATA, INFO, true),
	ISSUE_WATCHED(DATA, INFO, true),
	ISSUE_UNWATCHED(DATA, INFO, true),
	// An issue shared with somebody outside its project (HIN-136), and taken back.
	ISSUE_PARTICIPANT_ADDED(DATA, INFO, true),
	ISSUE_PARTICIPANT_REMOVED(DATA, INFO, true),
	// A lead or admin changing or removing someone else's logged time. Editing
	// one's own entries is not audited — it is the ordinary use of the feature.
	TIME_ENTRY_UPDATED(DATA, NOTICE, true),
	TIME_ENTRY_DELETED(DATA, NOTICE, true),
	// Time booked onto somebody else's account: today only a smart commit does
	// this, crediting the commit author while the push is made by whoever holds
	// the repository. The author line of a commit is text anyone can write, so
	// the one thing that makes a wrong attribution findable afterwards is this
	// entry — actor is who pushed, target is who was credited.
	TIME_ENTRY_CREATED_FOR(DATA, NOTICE, true),
	// The four below record ordinary use of the module by the person it belongs
	// to: filing an entry, and starting, stopping or discarding one's own timer.
	// They are off by default and that is the whole point. A complete record of
	// when somebody started and stopped working is objectively suitable for
	// monitoring their behaviour (§ 87 Abs. 1 Nr. 6 BetrVG), so switching it on
	// is a decision the works parties make, not a default a deployment inherits.
	// The names exist regardless, because a name is a wire contract and adding it
	// later would date every record written before it.
	TIME_ENTRY_CREATED(DATA, INFO, false),
	TIME_TIMER_STARTED(DATA, INFO, false),
	TIME_TIMER_STOPPED(DATA, INFO, false),
	TIME_TIMER_DISCARDED(DATA, INFO, false),
	// Handing a period in and what became of it. On by default, unlike the four
	// above, and for the opposite reason: these are not a record of when somebody
	// worked but of a decision somebody made *about* their record — who signed a
	// period off, who sent it back and why, who reopened one that was already
	// approved. Six months later the only way to answer "who reopened January"
	// is a line with a name on it.
	TIMESHEET_SUBMITTED(DATA, INFO, true),
	TIMESHEET_WITHDRAWN(DATA, INFO, true),
	TIMESHEET_APPROVED(DATA, NOTICE, true),
	TIMESHEET_REJECTED(DATA, NOTICE, true),
	TIMESHEET_REOPENED(DATA, WARNING, true),
	// Somebody asking for a frozen entry of their own to be opened (Art. 16
	// DSGVO). The ask changes nothing by itself, which is exactly why it has to
	// be recorded: otherwise the only trace of a refused correction is a chat
	// message.
	TIME_CORRECTION_REQUESTED(DATA, NOTICE, true),
	// The answer to such a request, addressed to the person who asked. It carries
	// the metadata.workItem of the request, so it appears in the entry's own history
	// right below the question it answers.
	TIME_CORRECTION_ANSWERED(DATA, NOTICE, true),
	// Somebody asking an administrator to open days they cannot record yet —
	// beyond maxDaysBack or before the lock date — because there is no entry yet
	// to ask a correction about (R9).
	TIME_BACKFILL_REQUESTED(DATA, NOTICE, true),
	// An administrator opening such days for that one person, and taking the
	// grant back. WARNING like a lock exception: it makes closed days writable.
	TIME_BACKFILL_GRANTED(DATA, WARNING, true),
	TIME_BACKFILL_REVOKED(DATA, NOTICE, true),
	// One night's retention sweep and what it did, as counters. The operator's
	// storage-limitation policy deletes records; the record that it did must not
	// go with them.
	TIME_RETENTION_RUN(DATA, NOTICE, true),

	// --- Time-tracking configuration (policies, tags, per-project settings) ---
	// An operator changing what the module demands or freezes. On by default:
	// these are decisions *about* people rather than records of them, and a lock
	// date that moved without a trace is the one change nobody can reconstruct
	// afterwards.
	TIME_POLICY_CHANGED(CONFIGURATION, WARNING, true),
	TIME_LOCK_CHANGED(CONFIGURATION, WARNING, true),
	TIME_TAG_CREATED(CONFIGURATION, INFO, true),
	TIME_TAG_UPDATED(CONFIGURATION, NOTICE, true),
	TIME_TAG_DELETED(CONFIGURATION, NOTICE, true),
	TIME_PROJECT_SETTINGS_CHANGED(CONFIGURATION, NOTICE, true),
	// A sprint's time budget set, changed or removed (HIN-156).
	TIME_SPRINT_SETTINGS_CHANGED(CONFIGURATION, NOTICE, true),
	// Reopening a span inside the freeze, and closing it again. WARNING like the
	// lock date itself: an exception is the one way an archived month becomes
	// editable, so it is the record somebody looks for when a closed period has
	// changed.
	TIME_LOCK_EXCEPTION_ADDED(CONFIGURATION, WARNING, true),
	TIME_LOCK_EXCEPTION_REMOVED(CONFIGURATION, NOTICE, true),

	// --- Availability (HIN-91) -------------------------------------------------
	// An administrator keeping somebody else's working-time pattern or absences.
	// A person keeping their own is ordinary use and not recorded, for the same
	// reason TIME_ENTRY_CREATED is off: when somebody is away is theirs. The
	// records name the change and the span of an absence, never its type or note:
	// a sick day is health data, and the log outlives the absence.
	AVAILABILITY_SCHEDULE_CHANGED(DATA, NOTICE, true),
	AVAILABILITY_TIME_OFF_CHANGED(DATA, NOTICE, true),
	// Holiday calendars are instance configuration. An import names the feed's
	// host, never its address, which is a credential.
	AVAILABILITY_CALENDAR_CHANGED(CONFIGURATION, NOTICE, true),
	AVAILABILITY_HOLIDAYS_CHANGED(CONFIGURATION, INFO, true),
	AVAILABILITY_HOLIDAYS_IMPORTED(CONFIGURATION, NOTICE, true),

	// --- Absence management 2.0 (HIN-116) --------------------------------------
	// The catalogue of absence types is instance configuration, like tags and
	// holiday calendars: what an operator offers, not what anybody took.
	TIME_OFF_TYPE_CHANGED(CONFIGURATION, NOTICE, true),
	// An entitlement and a booking are statements about one person's claim, so
	// they are DATA and they name the type, the year and the amount — never the
	// reason text of a sick type, which is health data the log would outlive.
	// WARNING for the booking: a balance is a claim somebody has, and "who moved
	// my days, when and why" is the question this log exists to answer.
	TIME_OFF_ENTITLEMENT_CHANGED(DATA, NOTICE, true),
	TIME_OFF_LEDGER_BOOKED(DATA, WARNING, true),
	// Joining and leaving dates: the only personal facts the module keeps, and
	// only because waiting period, twelfths and settlement cannot be computed
	// without them (§§ 4, 5, 7 Abs. 4 BUrlG).
	TIME_OFF_EMPLOYMENT_CHANGED(DATA, NOTICE, true),

	// --- Absence management 2.0 (HIN-117) --------------------------------------
	// Asking for time off, and what became of the asking. DATA because a request
	// is a statement about one person, and WARNING on the decision because "who
	// granted these days, and who refused them" is the question § 7 Abs. 1 BUrlG
	// makes answerable at all.
	//
	// The records name the span and the amount — never the note, never the reason
	// a decision gives, and never the type on a sick report. A reason may name an
	// illness or a recognised disability (§ 208 SGB IX); in the audit log it would
	// outlive the account, survive the module being switched off and be readable by
	// every administrator. Those sentences stay on the request, where they go when
	// it does (Art. 9 DSGVO).
	TIME_OFF_REQUEST_SUBMITTED(DATA, NOTICE, true),
	TIME_OFF_REQUEST_APPROVED(DATA, WARNING, true),
	TIME_OFF_REQUEST_REJECTED(DATA, WARNING, true),
	TIME_OFF_REQUEST_WITHDRAWN(DATA, NOTICE, true),
	// A request changed by the person while it waits: the new span and amount, like
	// the filing it replaces — never what the note now says.
	TIME_OFF_REQUEST_EDITED(DATA, NOTICE, true),
	TIME_OFF_REQUEST_CANCELLED(DATA, WARNING, true),
	// Reporting sickness is a notification, not a request (§ 5 EFZG, R11), so it
	// has no decision to record — only that a report was made, for whom and when.
	TIME_OFF_SICK_REPORTED(DATA, NOTICE, true),

	// --- Absence management 2.0 (HIN-119) --------------------------------------
	// The notice that leave is about to lapse is the evidence a lapse needs (BAG
	// 19.02.2019 – 9 AZR 541/15): who was told, how much and by when. Kept out of
	// the audit retention for that reason — AuditRetentionJob never deletes it.
	TIME_OFF_EXPIRY_NOTICE_SENT(DATA, NOTICE, true),
	// A keeper confirming or dismissing a proposed lapse after long illness: a
	// decision about one person's claim, with the reason kept on the proposal.
	TIME_OFF_PROPOSAL_DECIDED(DATA, WARNING, true),
	// The report on absences and balances left the system as a file: format, rows
	// and a fingerprint of the filter, never the names in it.
	TIME_OFF_REPORT_EXPORTED(DATA, INFO, true),
	// One night's yearly run and one night's absence retention: what they booked
	// and what they removed, as counts.
	TIME_OFF_YEAR_RUN(DATA, NOTICE, true),
	TIME_OFF_RETENTION_RUN(DATA, NOTICE, true),
	// Billing (HIN-96). A rate written, changed or removed: who and which target, and the amount
	// only for revenue — a cost rate is what a person costs, and the log is read more widely.
	BILLING_RATE_CREATED(DATA, NOTICE, true),
	BILLING_RATE_UPDATED(DATA, NOTICE, true),
	BILLING_RATE_DELETED(DATA, NOTICE, true),
	// An invoice drafted or thrown away, issued (numbered and frozen, its entries billed),
	// reversed by a credit note, or taken out as a file. Never the recipient or the lines.
	INVOICE_CREATED(DATA, INFO, true),
	INVOICE_DELETED(DATA, INFO, true),
	INVOICE_ISSUED(DATA, NOTICE, true),
	INVOICE_CREDITED(DATA, WARNING, true),
	INVOICE_EXPORTED(DATA, INFO, true),

	// --- Integration (Personal Access Tokens + MCP writes) -------------------
	PAT_CREATED(INTEGRATION, NOTICE, true),
	PAT_REVOKED(INTEGRATION, NOTICE, true),
	PAT_DELETED(INTEGRATION, NOTICE, true),
	MCP_ISSUE_CREATED(INTEGRATION, INFO, true),
	MCP_ISSUE_UPDATED(INTEGRATION, INFO, true),
	MCP_COMMENT_ADDED(INTEGRATION, INFO, true),
	MCP_COMMENT_EDITED(INTEGRATION, INFO, true),
	MCP_COMMENT_DELETED(INTEGRATION, NOTICE, true),
	MCP_KB_CREATED(INTEGRATION, INFO, true),
	MCP_KB_UPDATED(INTEGRATION, INFO, true),
	MCP_KB_DELETED(INTEGRATION, NOTICE, true),
	MCP_WORK_LOGGED(INTEGRATION, INFO, true),
	MCP_WORK_DELETED(INTEGRATION, NOTICE, true),
	MCP_WORK_UPDATED(INTEGRATION, INFO, true),
	// A token starting, stopping or discarding its holder's timer (HIN-97). Off by default for
	// the reason TIME_TIMER_* are: a line per start and stop is a record of when somebody began
	// and ended work (§ 87 Abs. 1 Nr. 6 BetrVG), and naming the agent that pressed the button
	// would add how. Switching them on is for the works parties to decide.
	MCP_TIMER_STARTED(INTEGRATION, INFO, false),
	MCP_TIMER_STOPPED(INTEGRATION, INFO, false),
	MCP_TIMER_DISCARDED(INTEGRATION, INFO, false),
	MCP_SPRINT_CREATED(INTEGRATION, INFO, true),
	MCP_SPRINT_UPDATED(INTEGRATION, INFO, true),
	MCP_SPRINT_STARTED(INTEGRATION, NOTICE, true),
	MCP_SPRINT_COMPLETED(INTEGRATION, NOTICE, true),
	MCP_ATTACHMENT_READ(INTEGRATION, INFO, true),
	MCP_OAUTH_AUTHORIZED(INTEGRATION, NOTICE, true),

	// --- Project templates (HIN-120) -------------------------------------------
	// Switching the module on or off for the whole instance. CONFIGURATION and on
	// by default, like every other master switch: a feature that can copy whole
	// projects appearing or disappearing is a decision worth being able to trace.
	PROJECT_TEMPLATES_POLICY_CHANGED(CONFIGURATION, WARNING, true),
	// Moving a project's event date, with the number of deadlines that followed it and the
	// number left where somebody put them by hand. DATA rather than CONFIGURATION: it rewrites
	// dates people planned around, and "why is this due a week later" has to be answerable.
	PROJECT_SCHEDULE_SHIFTED(DATA, NOTICE, true),
	// Copying a whole project, with the source, the copy and how much came along. DATA and on
	// by default: a copy carries descriptions and files out of one project into another, and
	// "where did this second project come from" has to have an answer.
	PROJECT_COPIED(DATA, NOTICE, true),
	// Marking a project as a template, and unmarking it. CONFIGURATION: it changes where the
	// project is listed for everybody and offers a button that creates whole projects.
	PROJECT_TEMPLATE_MARKED(CONFIGURATION, NOTICE, true),
	// Creating a project from a template in one step. Its own name beside PROJECT_COPIED,
	// because "where did our twelve event projects come from" is a different question from
	// "who copied this one project".
	PROJECT_INSTANTIATED(DATA, NOTICE, true),
	// A knowledge-base page moved to another place (project, team, private), with its
	// subpages (HIN-129). Who reads it changes with it.
	ARTICLE_MOVED(DATA, NOTICE, true),

	// --- Shift planning (HIN-43) -------------------------------------------------
	// Events and their shifts created, changed, cancelled or deleted. DATA and INFO: a plan that
	// people rely on changed, and "who moved the Saturday shift" has to be answerable. The metadata
	// carries ids and numbers, never a title or a place, because an event's name can say more about
	// a person than the log should. Written after the commit, never from inside the transaction.
	SHIFT_EVENT_CREATED(DATA, INFO, true),
	SHIFT_EVENT_UPDATED(DATA, INFO, true),
	SHIFT_EVENT_CANCELLED(DATA, INFO, true),
	SHIFT_EVENT_DELETED(DATA, INFO, true),
	SHIFT_CREATED(DATA, INFO, true),
	SHIFT_UPDATED(DATA, INFO, true),
	SHIFT_DELETED(DATA, INFO, true),
	// --- Shift planning: who is on a shift, and who plans (HIN-45) -------------------
	// A place taken (by a planner or the person, meta "self"), confirmed, declined or freed. RELEASED
	// is any freeing of a place: the person withdrawing (meta "self"), a planner taking them off,
	// the system when the membership or the account ended or a waiting-list deadline lapsed (no
	// actor, meta "reason"). Its label says what happened to the place, never who did it.
	SHIFT_ASSIGNMENT_CREATED(DATA, INFO, true),
	SHIFT_ASSIGNMENT_CONFIRMED(DATA, INFO, true),
	SHIFT_ASSIGNMENT_DECLINED(DATA, INFO, true),
	SHIFT_ASSIGNMENT_RELEASED(DATA, INFO, true),
	// The planner role given or taken: a right below the lead, so always with actor and target.
	// NOTICE like other changes of who may do what in a project.
	SHIFT_PLANNER_GRANTED(DATA, NOTICE, true),
	SHIFT_PLANNER_REVOKED(DATA, NOTICE, true),
	// --- Shift planning: the calendar feed (HIN-47) -----------------------------------
	// A person made or ended the secret address their calendar app reads their shifts from. Actor
	// only: the token is never recorded, not even in part. NOTICE: whoever holds the address reads
	// the person's shifts without signing in.
	SHIFT_FEED_TOKEN_CREATED(DATA, NOTICE, true),
	SHIFT_FEED_TOKEN_REVOKED(DATA, NOTICE, true),
	// --- Shift planning: series (HIN-161) ----------------------------------------------
	// A series created, changed from an occurrence on (split, or all future occurrences cancelled)
	// or deleted from an occurrence on. Meta: project, series ids and how many occurrences, no title.
	SHIFT_SERIES_CREATED(DATA, INFO, true),
	SHIFT_SERIES_UPDATED(DATA, INFO, true),
	SHIFT_SERIES_DELETED(DATA, INFO, true),
	// --- Shift planning: the plan as a file (HIN-163) ------------------------------------
	// An event's plan exported as PDF, Word or workbook. Meta: event id, format and whether the
	// file names people (only planners may), never the title. Names on paper have left the access
	// control, so who took them out has to be answerable.
	SHIFT_PLAN_EXPORTED(DATA, INFO, true),
	// --- Shift planning through MCP (HIN-164) --------------------------------------------
	// A token signing its holder up, withdrawing, confirming or declining a place, or a planner's
	// token putting somebody on a shift or taking them off. Off by default like MCP_TIMER_*: the
	// SHIFT_ASSIGNMENT_* record of the same change is written anyway, and naming the agent that
	// pressed the button adds how somebody plans their work (§ 87 Abs. 1 Nr. 6 BetrVG). Meta:
	// assignment, shift, event and project ids and the status, never a title.
	MCP_SHIFT_SELF_ASSIGNED(INTEGRATION, INFO, false),
	MCP_SHIFT_ASSIGNED_BY_PLANNER(INTEGRATION, INFO, false),
	MCP_SHIFT_RELEASED(INTEGRATION, INFO, false),
	MCP_SHIFT_CONFIRMED(INTEGRATION, INFO, false),
	MCP_SHIFT_DECLINED(INTEGRATION, INFO, false),
	MCP_SHIFT_REMOVED(INTEGRATION, INFO, false),

	// --- Moderation (HIN-170) ------------------------------------------------------------------
	// Always recorded, and with nothing but the case's id: an allegation against a named person
	// is data under Art. 10 GDPR, and no feed is the place for it. Category and reason stay in the
	// case's history.
	MODERATION_CASE_CREATED(MODERATION, NOTICE, true),
	MODERATION_CASE_CLAIMED(MODERATION, INFO, true),
	MODERATION_REPORTER_REVEALED(MODERATION, WARNING, true),
	MODERATION_EVIDENCE_REVEALED(MODERATION, WARNING, true),
	MODERATION_EVIDENCE_VIEWED(MODERATION, NOTICE, true),
	// HIN-171: a decision, a removal undone, an appeal entered from a reply or decided, a legal hold.
	MODERATION_DECIDED(MODERATION, NOTICE, true),
	MODERATION_RESTORED(MODERATION, WARNING, true),
	MODERATION_APPEAL_RECORDED(MODERATION, INFO, true),
	MODERATION_APPEAL_DECIDED(MODERATION, NOTICE, true),
	MODERATION_LEGAL_HOLD_CHANGED(MODERATION, WARNING, true),
	// HIN-175: a version of the house rules, which acceptances and decisions point at, and the
	// switch that lets new accounts in without anybody approving them.
	MODERATION_RULES_VERSION_CREATED(MODERATION, NOTICE, true),
	ACCOUNT_APPROVAL_CHANGED(MODERATION, WARNING, true),
	/** The text check's switches or own lists changed (HIN-176): how many terms, never which. */
	MODERATION_FILTER_CHANGED(MODERATION, NOTICE, true);

	/**
	 * Recorded whatever the settings say. Each is the trace of an act that opens a way into
	 * an account and would otherwise leave none: who was made organisation admin or
	 * administrator, whose sign-in address an administrator changed, and, since HIN-179,
	 * which account an SSO sign-in bound by its address and whose binding an administrator
	 * undid, which lets the next sign-in with that address bind the account again. An
	 * administrator must not be able to switch off the record of either. And, since HIN-170,
	 * every step of moderation: who opened, took, uncovered or looked at a case is what a person
	 * affected by it may ask about, so its record cannot depend on a setting. Since HIN-172 also
	 * every suspension, its lifting and its end. Since HIN-175 every version of the house rules,
	 * which a person's acceptance proves, and every change to who gets in without approval.
	 * Since HP-24 every Apple or Google identity bound to an account or freed from it.
	 */
	public static final java.util.Set<AuditAction> ALWAYS_RECORDED =
			java.util.EnumSet.of(USER_ROLE_CHANGED, USER_EMAIL_CHANGED, SSO_LINKED, USER_SSO_LINK_REMOVED,
					SOCIAL_LINKED, SOCIAL_UNLINKED,
					MODERATION_CASE_CREATED, MODERATION_CASE_CLAIMED, MODERATION_REPORTER_REVEALED,
					MODERATION_EVIDENCE_REVEALED, MODERATION_EVIDENCE_VIEWED, MODERATION_DECIDED,
					MODERATION_RESTORED, MODERATION_APPEAL_RECORDED, MODERATION_APPEAL_DECIDED,
					MODERATION_LEGAL_HOLD_CHANGED, USER_SUSPENDED, USER_SUSPENSION_LIFTED, USER_SUSPENSION_ENDED,
					MODERATION_RULES_VERSION_CREATED, ACCOUNT_APPROVAL_CHANGED, MODERATION_FILTER_CHANGED);

	private final AuditCategory category;
	private final AuditSeverity defaultSeverity;
	private final boolean defaultEnabled;

	AuditAction(AuditCategory category, AuditSeverity defaultSeverity, boolean defaultEnabled) {
		this.category = category;
		this.defaultSeverity = defaultSeverity;
		this.defaultEnabled = defaultEnabled;
	}

	public AuditCategory category() {
		return category;
	}

	public AuditSeverity defaultSeverity() {
		return defaultSeverity;
	}

	public boolean defaultEnabled() {
		return defaultEnabled;
	}

	/**
	 * Records about people's working time, approvals, absences and billing, and the
	 * organisation's rules for them. They belong to the organisation admins: the
	 * platform administrator's feed leaves them out, because a sick report or a
	 * refused timesheet is exactly what running the platform does not need.
	 */
	public boolean organisational() {
		String name = name();
		return name.startsWith("TIME_") || name.startsWith("TIMESHEET_")
				|| name.startsWith("AVAILABILITY_") || name.startsWith("BILLING_") || name.startsWith("INVOICE_")
				|| name.startsWith("MCP_WORK_") || name.startsWith("MCP_TIMER_")
				// Shift planning (HIN-43): who covers which shift is the organisation's business,
				// not the platform's.
				|| name.startsWith("SHIFT_") || name.startsWith("MCP_SHIFT_");
	}

	/** Records about absences: requests, sick reports, balances, the absence catalogue. */
	public boolean absence() {
		return name().startsWith("TIME_OFF_") || this == AVAILABILITY_TIME_OFF_CHANGED;
	}

	/**
	 * Records whose metadata names project content: issue keys, page ids, project
	 * keys. Shown without that metadata to readers who are not in the project; that
	 * something happened, when and by whom stays readable.
	 */
	public boolean content() {
		String name = name();
		return name.startsWith("ISSUE_") || name.startsWith("MCP_ISSUE") || name.startsWith("MCP_COMMENT")
				|| name.startsWith("MCP_KB") || name.startsWith("MCP_SPRINT") || this == MCP_ATTACHMENT_READ
				|| this == ARTICLE_MOVED || (name.startsWith("PROJECT_") && category == AuditCategory.DATA)
				// Shift records name a project's events and shifts by id (HIN-43).
				|| name.startsWith("SHIFT_") || name.startsWith("MCP_SHIFT_");
	}
}
