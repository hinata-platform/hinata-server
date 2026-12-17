package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.issue.IssueComment;
import com.ahmadre.hinata.issue.IssueCommentRepository;
import com.ahmadre.hinata.issue.IssueService;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.richtext.RichTextService;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.storage.AttachmentStore;
import com.ahmadre.hinata.storage.StorageService;
import com.ahmadre.hinata.storage.UploadCandidate;
import com.ahmadre.hinata.storage.UploadKind;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.user.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What a review instance has beyond the demo workspace: the accounts the app stores' reviewers
 * sign in with, sign-in through Apple and Google without approval, and something for each kind of
 * content a reviewer is asked to find "Report" on.
 *
 * <ul>
 * <li>{@value #REVIEWER} ("App Review"), a member, and {@value #MODERATOR} ("App Review
 * Moderator"), a moderator without administration. Both confirmed, without two-step
 * verification, members of HIN and of the join projects. Passwords from the configuration.</li>
 * <li>Sign-in: local sign-in on, self-registration off (no mail to any address from an open
 * instance), approval off, Apple and Google on without a domain list. Apple and Google are offered
 * once Connect offers them.</li>
 * <li>Moderation: contact, operator and imprint from the configuration, the text check's defaults,
 * and on one issue in HIN a comment worth reporting, a voice message and a file, so each kind of
 * content can be reported as the reviewer and decided as the moderator. No report is seeded: the
 * core does not reach into moderation.</li>
 * </ul>
 */
@Slf4j
@Component
@Profile("demo")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "hinata.demo.seed", havingValue = "true")
class DemoReviewSeed {

	static final String REVIEWER = "reviewer";
	static final String MODERATOR = "moderator";

	/** The issue in HIN the moderation content is put on. */
	static final String MODERATION_ISSUE = "Adaptive icon clips on Android 13 themed mode";
	static final String SPAM_COMMENT = "Off topic, sorry: I am giving away free gift cards this week, "
			+ "just sign up through the link in my profile!";
	static final String ATTACHMENT_NAME = "release-checklist.txt";

	private final DemoSeeder seeder;
	private final DemoProjectJoin projectJoin;
	private final HinataProperties properties;
	private final SettingsService settings;
	private final UserService userService;
	private final UserRepository users;
	private final PasswordEncoder passwordEncoder;
	private final MongoTemplate mongo;
	private final IssueService issueService;
	private final IssueCommentRepository comments;
	private final RichTextService richText;
	private final StorageService storage;
	private final AttachmentStore attachments;

	/** Right after the workspace was seeded: [hin] with [admin] and the [personas]. */
	void seed(Project hin, User admin, List<User> personas) {
		applySettings();
		User reviewer = account(REVIEWER, "App Review", Set.of(Role.MEMBER), seeder.passwords().reviewer());
		User moderator = account(MODERATOR, "App Review Moderator", Set.of(Role.MODERATOR, Role.MEMBER),
				seeder.passwords().moderator());
		for (User account : List.of(reviewer, moderator)) {
			mongo.updateFirst(Query.query(Criteria.where("_id").is(hin.getId())),
					new Update().addToSet("memberIds", account.getId()), Project.class);
			projectJoin.join(account.getId());
		}
		moderationContent(hin, admin, personas);
	}

	/**
	 * On a start with the workspace in place: the sign-in settings again, and the three accounts
	 * people sign in with take the configured passwords, so new passwords need only a restart.
	 */
	void refresh() {
		applySettings();
		syncPassword("admin", seeder.passwords().admin());
		keepUsable();
	}

	/**
	 * Keeps the two review accounts the way every reviewer finds them: there, with the configured
	 * password and without two-step verification. Reviewers share them, so one who deletes the
	 * account, changes its password or turns on two-step verification would lock the others out
	 * until the next reset; this puts it back. Runs at start and on every reset tick.
	 */
	void keepUsable() {
		keep(REVIEWER, "App Review", Set.of(Role.MEMBER), seeder.passwords().reviewer());
		keep(MODERATOR, "App Review Moderator", Set.of(Role.MODERATOR, Role.MEMBER), seeder.passwords().moderator());
	}

	/** The sign-in and moderation settings of a review instance; nothing else is touched. */
	void applySettings() {
		ServerSettings stored = settings.get();
		ServerSettings.App app = stored.getApp();
		app.setLocalAuthEnabled(true);
		app.setRegistrationEnabled(false);
		app.setRequireAdminApproval(false);
		app.setSocialAppleEnabled(true);
		app.setSocialGoogleEnabled(true);
		app.setSocialAllowedDomains(new ArrayList<>());
		ServerSettings.Moderation moderation = stored.moderationOrDefault();
		HinataProperties.Demo demo = properties.getDemo();
		if (hasText(demo.getModerationContact())) {
			moderation.setContactEmail(demo.getModerationContact().strip());
		}
		if (hasText(demo.getOperatorName())) {
			moderation.setOperatorName(demo.getOperatorName().strip());
		}
		if (hasText(demo.getImprintUrl())) {
			moderation.setImprintUrl(demo.getImprintUrl().strip());
		}
		if (moderation.getFilter() == null) {
			// Refuse what is clearly a violation, put nothing before moderation on a guess.
			ServerSettings.Filter filter = new ServerSettings.Filter();
			filter.setBlockEnabled(true);
			filter.setFlagEnabled(false);
			moderation.setFilter(filter);
		}
		stored.setModeration(moderation);
		settings.save(stored);
	}

	private User account(String username, String displayName, Set<Role> roles, String password) {
		User account = userService.createLocal(seeder.address(username), username, displayName, password, roles);
		account.setTitle("App Store review");
		seeder.applyAccountDefaults(account);
		return users.save(account);
	}

	/** Creates the review account [username] when it is gone, else puts back what a reviewer changed. */
	private void keep(String username, String displayName, Set<Role> roles, String password) {
		User account = users.findByUsernameIgnoreCase(username).orElse(null);
		if (account == null) {
			User created = account(username, displayName, roles, password);
			mongo.updateFirst(Query.query(Criteria.where("key").is("HIN")),
					new Update().addToSet("memberIds", created.getId()), Project.class);
			projectJoin.join(created.getId());
			log.info("[demo] review account {} created again", username);
			return;
		}
		syncPassword(username, password);
		if (account.isTotpEnabled() || account.getTotpSecret() != null || account.getTotpPendingSecret() != null
				|| (account.getRecoveryCodeHashes() != null && !account.getRecoveryCodeHashes().isEmpty())) {
			mongo.updateFirst(Query.query(Criteria.where("_id").is(account.getId())),
					new Update().set("totpEnabled", false).unset("totpEnabledAt").unset("totpSecret")
							.unset("totpPendingSecret").set("recoveryCodeHashes", new ArrayList<String>()),
					User.class);
			log.info("[demo] two-step verification of {} turned off again", username);
		}
	}

	/** Sets [password] on [username] when it no longer matches; nothing when the account is gone. */
	private void syncPassword(String username, String password) {
		User account = users.findByUsernameIgnoreCase(username).orElse(null);
		if (account == null) {
			return;
		}
		if (account.getPasswordHash() != null && passwordEncoder.matches(password, account.getPasswordHash())) {
			return;
		}
		Instant now = Instant.now();
		mongo.updateFirst(Query.query(Criteria.where("_id").is(account.getId())),
				new Update().set("passwordHash", passwordEncoder.encode(password)).set("passwordChangedAt", now),
				User.class);
		log.info("[demo] password of {} set from the configuration", username);
	}

	// ---- moderation content ------------------------------------------------

	private void moderationContent(Project hin, User admin, List<User> personas) {
		Issue issue = mongo.findOne(Query.query(Criteria.where("projectId").is(hin.getId())
				.and("title").is(MODERATION_ISSUE)), Issue.class);
		if (issue == null || personas.size() < 5) {
			return;
		}
		User jonas = personas.get(4);
		User mei = personas.get(3);
		try {
			issueService.addComment(issue.getId(), richText.fromMarkdown(SPAM_COMMENT), jonas);
		} catch (RuntimeException ex) {
			log.warn("[demo] the comment to report was not seeded: {}", ex.getMessage());
		}
		if (!storage.isConfigured()) {
			return;
		}
		try {
			voiceMessage(issue, mei);
			attachment(issue, admin);
		} catch (RuntimeException ex) {
			log.warn("[demo] the voice message or the file was not seeded: {}", ex.getMessage());
		}
	}

	private void voiceMessage(Issue issue, User author) {
		byte[] audio = tone();
		StorageService.Stored stored = storage.putUserObject(StorageService.newObjectKey("voice/"),
				UploadCandidate.of(UploadKind.VOICE, audio, "audio/wav", "voice-note.wav"));
		List<Integer> peaks = new ArrayList<>();
		for (int i = 0; i < 40; i++) {
			peaks.add(20 + (int) Math.round(60 * Math.abs(Math.sin(i / 3.0))));
		}
		comments.save(IssueComment.builder()
				.issueId(issue.getId())
				.authorId(author.getId())
				.type(IssueComment.Type.VOICE)
				.voice(IssueComment.Voice.builder()
						.objectKey(stored.objectKey())
						.durationMs(TONE_MILLIS)
						.peaks(peaks)
						.size(stored.size())
						.contentType(stored.contentType())
						.build())
				.createdAt(Instant.now())
				.build());
	}

	private void attachment(Issue issue, User uploader) {
		byte[] text = ("Release checklist\n\n- Store screenshots checked\n- Review notes updated\n"
				+ "- Demo server reachable\n").getBytes(StandardCharsets.UTF_8);
		StorageService.Stored stored = storage.upload(
				UploadCandidate.of(UploadKind.ATTACHMENT, text, "text/plain", ATTACHMENT_NAME), "");
		attachments.add(issue.getId(), Issue.Attachment.builder()
				.id(UUID.randomUUID().toString())
				.fileName(ATTACHMENT_NAME)
				.contentType(stored.contentType())
				.size(stored.size())
				.objectKey(stored.objectKey())
				.uploaderId(uploader.getId())
				.uploadedAt(Instant.now())
				.build());
	}

	static final int TONE_MILLIS = 1500;
	private static final int SAMPLE_RATE = 8000;

	/** A short, quiet two-note chime as 16-bit mono WAV, made here so no audio file ships with the server. */
	static byte[] tone() {
		int samples = SAMPLE_RATE * TONE_MILLIS / 1000;
		ByteBuffer pcm = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < samples; i++) {
			double t = (double) i / SAMPLE_RATE;
			double frequency = i < samples / 2 ? 523.25 : 659.25;
			double envelope = Math.min(1.0, Math.min(i, samples - i) / (SAMPLE_RATE * 0.05));
			pcm.putShort((short) (Math.sin(2 * Math.PI * frequency * t) * envelope * 6000));
		}
		ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
		header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samples * 2)
				.put("WAVE".getBytes(StandardCharsets.US_ASCII))
				.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
				.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort((short) 2).putShort((short) 16)
				.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples * 2);
		ByteArrayOutputStream out = new ByteArrayOutputStream(44 + samples * 2);
		out.writeBytes(header.array());
		out.writeBytes(pcm.array());
		return out.toByteArray();
	}

	private static boolean hasText(String value) {
		return value != null && !value.isBlank();
	}
}
