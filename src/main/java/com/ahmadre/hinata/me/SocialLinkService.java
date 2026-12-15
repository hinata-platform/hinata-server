package com.ahmadre.hinata.me;

import com.ahmadre.hinata.audit.AuditAction;
import com.ahmadre.hinata.audit.AuditService;
import com.ahmadre.hinata.auth.social.AppleTokens;
import com.ahmadre.hinata.auth.social.SocialAvailability;
import com.ahmadre.hinata.auth.social.SocialLinkCodes;
import com.ahmadre.hinata.auth.social.SocialProfile;
import com.ahmadre.hinata.auth.social.SocialVerification;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.common.UserWords;
import com.ahmadre.hinata.notification.NotificationService;
import com.ahmadre.hinata.user.SocialAccounts;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Linking Apple or Google from inside an account, and letting go of one (HP-24, SPEC 6.5).
 *
 * <p>A link binds a new way into the account, so it asks for what the account already has: its
 * password, or a code from its authenticator or a recovery code. An account that has neither, one
 * made by Apple or Google, sets a password first. SSO accounts are the directory's and link
 * nothing. Letting go is refused where it would leave the account without a way in.
 */
@Service
public class SocialLinkService {

	private final UserRepository users;
	private final SocialAccounts accounts;
	private final SocialVerification verification;
	private final SocialLinkCodes linkCodes;
	private final SocialAvailability availability;
	private final AppleTokens appleTokens;
	private final PasswordEncoder passwordEncoder;
	private final TotpService totp;
	private final RecoveryCodeService recoveryCodes;
	private final AuditService audit;
	private final NotificationService notifications;
	private final UserWords words;

	public SocialLinkService(UserRepository users, SocialAccounts accounts, SocialVerification verification,
			SocialLinkCodes linkCodes, SocialAvailability availability, AppleTokens appleTokens,
			PasswordEncoder passwordEncoder, TotpService totp, RecoveryCodeService recoveryCodes, AuditService audit,
			NotificationService notifications, UserWords words) {
		this.users = users;
		this.accounts = accounts;
		this.verification = verification;
		this.linkCodes = linkCodes;
		this.availability = availability;
		this.appleTokens = appleTokens;
		this.passwordEncoder = passwordEncoder;
		this.totp = totp;
		this.recoveryCodes = recoveryCodes;
		this.audit = audit;
		this.notifications = notifications;
		this.words = words;
	}

	/** How the owner confirms a link: the account's password, or a code from its authenticator or a recovery code. */
	public record Confirmation(String password, String totpCode) {
	}

	/** An ID token from Apple's or Google's own sheet, as for the native sign-in. */
	public record NativeToken(String idToken, String authorizationCode, String nonce, String name) {
	}

	public record Link(String provider, Instant linkedAt) {
	}

	/**
	 * The account's links, whether it has a password (without one, the last link cannot go), and
	 * the providers it could link now.
	 */
	public record Status(List<Link> links, boolean passwordSet, List<String> offered) {
	}

	public Status status(User user) {
		List<Link> links = user.getSocialLinks().stream().map(link -> new Link(link.provider(), link.linkedAt()))
				.toList();
		List<String> offered = user.isSso() ? List.of() : availability.offered();
		return new Status(links, user.hasPassword(), offered);
	}

	/** Links [provider] with a token from the app's own sheet. */
	public Status linkNatively(User user, String provider, NativeToken token, Confirmation confirmation) {
		mayLink(user);
		verification.requireOffered(provider);
		confirmationOffered(user, confirmation);
		SocialProfile profile = verification.checked(provider, token.idToken(), token.authorizationCode(),
				token.nonce(), token.name());
		return bind(user, profile, confirmation);
	}

	/**
	 * Links the provider a browser sign-in started with {@code link=1} came back with. The code
	 * carries only the checked profile: it binds nothing without this account's bearer, the
	 * verifier of the challenge it was issued for, and the confirmation.
	 */
	public Status completeLink(User user, String code, String verifier, Confirmation confirmation) {
		mayLink(user);
		confirmationOffered(user, confirmation);
		SocialProfile profile = linkCodes.redeem(code, verifier)
				.orElseThrow(() -> ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.linkCodeInvalid"));
		verification.requireOffered(profile.provider());
		return bind(user, profile, confirmation);
	}

	/** Lets go of [provider]; Apple is asked to forget the grant. */
	public Status unlink(User user, String provider) {
		if (!SocialVerification.PROVIDERS.contains(provider)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "error.sso.unknownProvider");
		}
		switch (accounts.unlink(user, provider)) {
			case NOT_LINKED -> throw ApiException.refusal(HttpStatus.NOT_FOUND, "error.social.notLinked",
					Map.of("provider", provider));
			case LAST_WAY_IN -> throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.lastWayIn",
					Map.of("provider", provider));
			case UNLINKED -> {
				// Below.
			}
		}
		if (SocialAvailability.APPLE.equals(provider)) {
			appleTokens.revokeAll(user.getId());
		}
		audit.event(AuditAction.SOCIAL_UNLINKED).actor(user).meta("provider", provider).log();
		notifications.notifySecurityAlert(user, words.of(user, "notify.security.socialUnlinked.title"),
				words.of(user, "notify.security.socialUnlinked.body", providerName(provider)));
		return status(reloaded(user));
	}

	private Status bind(User user, SocialProfile profile, Confirmation confirmation) {
		String provider = profile.provider();
		// Decided before the confirmation, so a recovery code is not spent on a link that cannot be.
		Optional<User> holder = users.findBySocialLink(provider, profile.subject());
		if (holder.isPresent() && !holder.get().getId().equals(user.getId())) {
			throw linkedElsewhere(provider);
		}
		if (holder.isPresent() || user.hasSocialLink(provider)) {
			throw alreadyLinked(provider);
		}
		confirm(user, confirmation, provider);
		switch (accounts.link(user, profile)) {
			case ALREADY_LINKED -> throw alreadyLinked(provider);
			case LINKED_ELSEWHERE -> throw linkedElsewhere(provider);
			case LINKED -> {
				// Below.
			}
		}
		appleTokens.keep(user.getId(), profile);
		audit.event(AuditAction.SOCIAL_LINKED).actor(user).meta("provider", provider).log();
		notifications.notifySecurityAlert(user, words.of(user, "notify.security.socialLinked.title"),
				words.of(user, "notify.security.socialLinked.body", providerName(provider)));
		return status(reloaded(user));
	}

	/** SSO accounts are the directory's: they link nothing. */
	private static void mayLink(User user) {
		if (user.isSso()) {
			throw ApiException.refusal(HttpStatus.FORBIDDEN, "error.social.linkNotAllowed");
		}
	}

	/**
	 * Refuses before anything is spent when the request cannot be confirmed: the account has no
	 * password and no authenticator (409), or the request names neither (400, with what the
	 * account can confirm with).
	 */
	private static void confirmationOffered(User user, Confirmation confirmation) {
		if (!user.hasPassword() && !user.isTotpEnabled()) {
			throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.confirmationUnavailable");
		}
		if (isBlank(confirmation.password()) && isBlank(confirmation.totpCode())) {
			List<String> methods = new ArrayList<>();
			if (user.hasPassword()) {
				methods.add("password");
			}
			if (user.isTotpEnabled()) {
				methods.add("totp");
			}
			throw ApiException.refusal(HttpStatus.BAD_REQUEST, "error.social.confirmationRequired",
					Map.of("methods", String.join(",", methods)));
		}
	}

	private void confirm(User user, Confirmation confirmation, String provider) {
		boolean confirmed;
		if (!isBlank(confirmation.password())) {
			confirmed = user.hasPassword() && passwordEncoder.matches(confirmation.password(), user.getPasswordHash());
		} else {
			confirmed = user.isTotpEnabled() && (totp.verify(user.getTotpSecret(), confirmation.totpCode())
					|| recoveryCodes.consume(user, confirmation.totpCode()));
		}
		if (!confirmed) {
			audit.event(AuditAction.SOCIAL_REFUSED).actor(user)
					.meta("provider", provider)
					.meta("reason", "confirmationFailed")
					.log();
			throw ApiException.refusal(HttpStatus.FORBIDDEN, "error.social.confirmationFailed");
		}
	}

	private User reloaded(User user) {
		return users.findById(user.getId()).orElse(user);
	}

	private static ApiException alreadyLinked(String provider) {
		return ApiException.refusal(HttpStatus.CONFLICT, "error.social.alreadyLinked", Map.of("provider", provider));
	}

	private static ApiException linkedElsewhere(String provider) {
		return ApiException.refusal(HttpStatus.CONFLICT, "error.social.linkedElsewhere", Map.of("provider", provider));
	}

	/** The name the person knows the provider by: a brand, the same in every language. */
	private static String providerName(String provider) {
		return SocialAvailability.APPLE.equals(provider) ? "Apple" : "Google";
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}
}
