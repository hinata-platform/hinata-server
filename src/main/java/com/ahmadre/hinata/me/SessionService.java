package com.ahmadre.hinata.me;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.user.SessionsRevokedEvent;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Creates, refreshes and revokes {@link RefreshSession} records — the per-device
 * sign-in list shown on the account screen. A session's id is embedded as the
 * refresh token's {@code sid} claim (see {@code TokenService}); deleting the
 * record revokes that device.
 */
@Service
@RequiredArgsConstructor
public class SessionService {

	private final RefreshSessionRepository sessions;
	private final HinataProperties properties;
	private final UserEvents userEvents;
	private final NotificationService notifications;
	private final com.ahmadre.hinata.common.UserWords words;
	private final ApplicationEventPublisher events;

	/** Sessions ended per write when many end at once. */
	private static final int REVOKE_BATCH = 1000;

	/** Opens a new session for a fresh sign-in. Best-effort device metadata. */
	public RefreshSession start(User user, String ip, String userAgent) {
		return start(user, ip, userAgent, false);
	}

	/**
	 * As {@link #start(User, String, String)}. [ownerTold] is set when the person was just sent a
	 * security notice about this very sign-in (an SSO binding, HIN-179): the notice about a new
	 * device would only repeat it.
	 */
	public RefreshSession start(User user, String ip, String userAgent, boolean ownerTold) {
		Instant now = Instant.now();
		Agent agent = parse(userAgent);
		// A device we've never seen before triggers a security alert (new sign-in).
		boolean knownDevice = sessions.findByUserIdOrderByLastActiveAtDesc(user.getId()).stream()
				.anyMatch(existing -> sameDevice(existing, agent));
		RefreshSession saved = sessions.save(RefreshSession.builder()
				.userId(user.getId())
				.kind(agent.kind())
				.os(agent.os())
				.client(agent.client())
				.app(agent.app())
				.ipMasked(mask(ip))
				.location(null)
				.createdAt(now)
				.lastActiveAt(now)
				.expiresAt(now.plusSeconds(properties.getJwt().getRefreshTokenSeconds()))
				.build());
		if (!knownDevice && !ownerTold) {
			notifyNewSignIn(user, saved);
		}
		return saved;
	}

	/** Two sessions are the "same device" when platform, client and form factor match. */
	private boolean sameDevice(RefreshSession existing, Agent agent) {
		return existing.getKind() == agent.kind()
				&& Objects.equals(osOf(existing), agent.os())
				&& Objects.equals(existing.getClient(), agent.client());
	}

	/**
	 * The session's operating system, or null when the user agent did not tell. Sessions opened
	 * before stored the placeholder "Unknown" instead of null; both read as not known, so such a
	 * session is still the same device as a new one from it and no list shows the placeholder.
	 */
	static String osOf(RefreshSession session) {
		String os = session.getOs();
		return os == null || os.isBlank() || LEGACY_UNKNOWN_OS.equals(os) ? null : os;
	}

	/** What sessions opened before stored for an operating system the user agent did not name. */
	private static final String LEGACY_UNKNOWN_OS = "Unknown";

	/** The client the native apps are stored as, see {@link #parse}. */
	static final String APP_CLIENT = "hinata app";

	/** The client a browser the user agent did not name is stored as. */
	static final String BROWSER_CLIENT = "Browser";

	/** Security alert for a sign-in from a device not previously seen for this user. */
	private void notifyNewSignIn(User user, RefreshSession session) {
		String device = describe(user, session);
		notifications.notifySecurityAlert(user,
				words.of(user, "notify.security.newSignIn.title"),
				words.of(user, "notify.security.newSignIn.body", device),
				NotificationService.SESSIONS_LINK);
	}

	/**
	 * "Client · OS" for an alert in the reader's language, e.g. "Hinata-App · iOS" or
	 * "Firefox · Linux". The OS is left out when the user agent did not name one (the native apps
	 * send Dart's default agent, which names none), never written as a placeholder.
	 */
	String describe(User user, RefreshSession session) {
		String client = session.getClient();
		String name = client == null || BROWSER_CLIENT.equals(client)
				? words.of(user, "notify.security.device.browser")
				: APP_CLIENT.equals(client) ? words.of(user, "notify.security.device.app") : client;
		String os = osOf(session);
		return os != null ? name + " · " + os : name;
	}

	/** Bumps the last-active timestamp on token refresh. Silent if revoked. */
	public void touch(String sessionId) {
		if (sessionId == null) return;
		sessions.findById(sessionId).ifPresent(session -> {
			session.setLastActiveAt(Instant.now());
			sessions.save(session);
		});
	}

	/** True when the session still exists (i.e. has not been revoked). */
	public boolean isActive(String sessionId) {
		return sessionId != null && sessions.existsById(sessionId);
	}

	public List<RefreshSession> list(String userId) {
		return sessions.findByUserIdOrderByLastActiveAtDesc(userId);
	}

	/** A person's sessions in figures: how many, and when the latest was last active (or null). */
	public record Activity(String id, int sessions, Instant lastActive) {

		public static final Activity NONE = new Activity(null, 0, null);

		/** The figures of [list], one person's sessions. */
		public static Activity of(List<RefreshSession> list) {
			Instant last = list.stream().map(RefreshSession::getLastActiveAt).filter(Objects::nonNull)
					.max(java.util.Comparator.naturalOrder()).orElse(null);
			return new Activity(null, list.size(), last);
		}
	}

	/** {@link Activity} of every person with a session, by user id, in one read. */
	public java.util.Map<String, Activity> activityByUser() {
		return sessions.activityByUser().stream()
				.collect(java.util.stream.Collectors.toMap(Activity::id, activity -> activity));
	}

	public Page<RefreshSession> list(String userId, Pageable pageable) {
		return sessions.findByUserIdOrderByLastActiveAtDesc(userId, pageable);
	}

	/** Revokes one session; only the owner may. No-op if it isn't theirs. */
	public void revoke(String userId, String sessionId) {
		sessions.findById(sessionId)
				.filter(session -> session.getUserId().equals(userId))
				.ifPresent(session -> {
					sessions.delete(session);
					userEvents.revoked(userId, sessionId); // sign that device out now
				});
	}

	public void revokeOthers(String userId, String keepSessionId) {
		if (keepSessionId != null) {
			sessions.deleteByUserIdAndIdNot(userId, keepSessionId);
		}
		else {
			sessions.deleteByUserId(userId);
		}
		userEvents.revokedOthers(userId, keepSessionId); // sign the other devices out now
	}

	public void revokeAll(String userId) {
		sessions.deleteByUserId(userId);
		userEvents.revokedAll(userId); // sign every device out now
		// And close the person's other streams, which would otherwise run out their half hour (HIN-172).
		events.publishEvent(new SessionsRevokedEvent(userId));
	}

	/**
	 * Ends every session opened before [cutoff] of the people in [userIds], or of everybody when
	 * that is null, and signs those devices out now. A session opened since is a sign-in after
	 * whatever the cutoff marks, and stays. Returns how many ended.
	 */
	public int revokeOpenedBefore(Instant cutoff, java.util.Collection<String> userIds) {
		List<RefreshSession> ended = userIds == null
				? sessions.findOpenedBefore(cutoff)
				: sessions.findOpenedBefore(userIds, cutoff);
		for (int from = 0; from < ended.size(); from += REVOKE_BATCH) {
			List<RefreshSession> batch = ended.subList(from, Math.min(ended.size(), from + REVOKE_BATCH));
			sessions.deleteAllById(batch.stream().map(RefreshSession::getId).toList());
			batch.forEach(session -> userEvents.revoked(session.getUserId(), session.getId()));
		}
		return ended.size();
	}

	/** Masks the last two octets of an IPv4 address (best-effort for IPv6). */
	static String mask(String ip) {
		if (ip == null || ip.isBlank()) return null;
		String[] parts = ip.split("\\.");
		if (parts.length == 4) {
			return parts[0] + "." + parts[1] + ".xx.xx";
		}
		int cut = ip.lastIndexOf(':');
		return cut > 0 ? ip.substring(0, cut) + ":xx" : ip;
	}

	record Agent(RefreshSession.Kind kind, String os, String client, String app) {
	}

	/** "iOS" as a word: as a bare substring it is inside words that have nothing to do with it. */
	private static final java.util.regex.Pattern IOS = java.util.regex.Pattern.compile("\\bios\\b");

	/** ChromeOS's "CrOS", which as a bare substring is inside "Microsoft". */
	private static final java.util.regex.Pattern CHROME_OS = java.util.regex.Pattern.compile("\\bcros\\b");

	/**
	 * Minimal User-Agent classification — enough to label a session row. A browser names its
	 * platform; the native apps send Dart's default agent ("Dart/3.10 (dart:io)"), which names
	 * none, or an agent of their own (e.g. "hinata/11.3 (iPhone; iOS 27.3)"), which does. An OS
	 * that cannot be told stays null rather than a placeholder.
	 */
	static Agent parse(String ua) {
		String s = ua == null ? "" : ua;
		String lower = s.toLowerCase();

		boolean native_ = lower.contains("hinata") || lower.contains("dart");
		String app = native_ ? "Mobile" : "Web";

		RefreshSession.Kind kind = RefreshSession.Kind.desktop;
		if (lower.contains("ipad") || lower.contains("tablet")) {
			kind = RefreshSession.Kind.tablet;
		}
		else if (lower.contains("iphone") || lower.contains("android") || lower.contains("mobile")) {
			kind = RefreshSession.Kind.phone;
		}

		String os = null;
		if (lower.contains("ipad")) os = "iPadOS";
		else if (lower.contains("iphone") || IOS.matcher(lower).find()) os = "iOS";
		else if (lower.contains("android")) os = "Android";
		else if (lower.contains("mac os") || lower.contains("macintosh") || lower.contains("macos")) os = "macOS";
		else if (lower.contains("windows")) os = "Windows";
		else if (CHROME_OS.matcher(lower).find()) os = "ChromeOS";
		else if (lower.contains("linux")) os = "Linux";

		String client = BROWSER_CLIENT;
		if (native_) client = APP_CLIENT;
		else if (lower.contains("edg")) client = "Edge";
		// CriOS and FxiOS are Chrome and Firefox on iOS, which say Safari as well.
		else if (lower.contains("chrome") || lower.contains("crios")) client = "Chrome";
		else if (lower.contains("firefox") || lower.contains("fxios")) client = "Firefox";
		else if (lower.contains("safari")) client = "Safari";

		return new Agent(kind, os, client, app);
	}
}
