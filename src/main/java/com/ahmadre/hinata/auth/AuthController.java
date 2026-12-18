package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.me.SocialLinkService;
import com.ahmadre.hinata.user.HouseRules;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Tag(name = "Auth")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuthController.class);

	private final AuthService authService;
	private final UserService userService;
	private final CurrentUser currentUser;
	private final JwtDecoder jwtDecoder;
	private final com.ahmadre.hinata.user.UserRepository users;
	private final com.ahmadre.hinata.config.ClientIpResolver clientIpResolver;
	private final SocialLinkService socialLinks;
	private final ObjectProvider<HouseRules> houseRules;

	/**
	 * [linkPledge] is the code a refused Apple or Google sign-in handed out (HP-71): it links that
	 * provider once the sign-in is complete, the second step included. [linkVerifier] is the
	 * verifier behind the challenge the app started that sign-in with; without it nothing links.
	 */
	public record LoginRequest(@NotBlank String identifier, @NotBlank String password,
			@Size(max = 128) String linkPledge, @Size(max = 128) String linkVerifier) {

		public LoginRequest(String identifier, String password) {
			this(identifier, password, null, null);
		}
	}

	public record RefreshRequest(@NotBlank String refreshToken) {
	}

	public record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {
	}

	/** [linkPledge] and [linkVerifier] as in {@link LoginRequest}, carried again into the second step. */
	public record TwoFactorRequest(@NotBlank String mfaToken, @NotBlank String code,
			@Size(max = 128) String linkPledge, @Size(max = 128) String linkVerifier) {

		public TwoFactorRequest(String mfaToken, String code) {
			this(mfaToken, code, null, null);
		}
	}

	/**
	 * Either a token pair (no 2FA) or a challenge prompting for a TOTP code. After a sign-in that
	 * carried a link pledge, [linkedProvider] names the provider it linked, or [linkRefused] says
	 * why it linked nothing (HP-71); both null otherwise.
	 */
	public record LoginResponse(boolean mfaRequired, String mfaToken, String accessToken,
			String refreshToken, Long expiresIn, UserResponse user, String linkedProvider, String linkRefused) {

		public LoginResponse(boolean mfaRequired, String mfaToken, String accessToken, String refreshToken,
				Long expiresIn, UserResponse user) {
			this(mfaRequired, mfaToken, accessToken, refreshToken, expiresIn, user, null, null);
		}
	}

	/**
	 * The signed-in person. [rulesPending] says whether they still have to accept the house rules
	 * and [rulesVersion] which version is current (HIN-175); both null on an instance without the
	 * rules, which an app built before them never reads.
	 */
	public record UserResponse(String id, String email, String username, String displayName,
			Set<String> roles, String avatarUrl, String title, String pronouns, String locale,
			String origin, Boolean rulesPending, Integer rulesVersion) {

		static UserResponse from(User user) {
			return from(user, null);
		}

		public static UserResponse from(User user, HouseRules rules) {
			return new UserResponse(user.getId(), user.getEmail(), user.getUsername(),
					user.getDisplayName(),
					user.getRoles().stream().map(Enum::name).collect(Collectors.toSet()),
					user.getAvatarUrl(), user.getTitle(), user.getPronouns(), user.getLocale(),
					user.getOrigin().name(),
					rules == null ? null : rules.pending(user),
					rules == null ? null : rules.currentVersion());
		}
	}

	@Operation(summary = "Login with email/username + password", description = "Returns a JWT access token and "
			+ "refresh token pair. With linkPledge and linkVerifier from a refused Apple or Google sign-in, a "
			+ "complete sign-in with the account's own password links that provider: linkedProvider names it, "
			+ "or linkRefused says why nothing was linked. With 2FA the pledge goes with the second step.")
	@ApiResponse(responseCode = "200", description = "Authenticated")
	@ApiResponse(responseCode = "401", description = "Bad credentials or account locked")
	@SecurityRequirements
	@PostMapping("/login")
	public LoginResponse login(@RequestBody @jakarta.validation.Valid LoginRequest request,
			HttpServletRequest http) {
		AuthService.AuthOutcome outcome = authService.login(request.identifier().trim(),
				request.password(), clientIpResolver.resolve(http), http.getHeader("User-Agent"));
		if (outcome.mfaRequired()) {
			// The pledge waits for the second step, which carries it again.
			return new LoginResponse(true, outcome.mfaToken(), null, null, null, null);
		}
		return withPledge(toLoginResponse(outcome.user(), outcome.tokens()), outcome.user(), outcome.password(),
				request.linkPledge(), request.linkVerifier());
	}

	@Operation(summary = "Complete a 2FA login challenge with a TOTP / recovery code", description = "Takes "
			+ "linkPledge and linkVerifier as /login does; they link only when the first step was the account's "
			+ "own password.")
	@SecurityRequirements
	@PostMapping("/2fa")
	public LoginResponse twoFactor(@RequestBody @jakarta.validation.Valid TwoFactorRequest request,
			HttpServletRequest http) {
		AuthService.LoginResult result = authService.completeMfa(request.mfaToken(),
				request.code().trim(), clientIpResolver.resolve(http), http.getHeader("User-Agent"));
		return withPledge(toLoginResponse(result.user(), result.tokens()), result.user(), result.password(),
				request.linkPledge(), request.linkVerifier());
	}

	/**
	 * [response], with what came of [pledge] once the sign-in is complete (HP-71). A pledge is
	 * taken only after the account's own password: a sign-in through the directory, or a second
	 * step after Apple or Google, links nothing.
	 */
	private LoginResponse withPledge(LoginResponse response, User user, boolean password, String pledge,
			String verifier) {
		if (pledge == null || pledge.isBlank()) {
			return response;
		}
		SocialLinkService.PledgeOutcome outcome;
		try {
			outcome = password ? socialLinks.redeemPledge(user, pledge, verifier)
					: socialLinks.refusePledge(user, pledge, verifier, "linkNotAllowed");
		} catch (RuntimeException failed) {
			// The sign-in is complete and its session issued: it stands, and the link is reported
			// as not made rather than the sign-in as failed.
			log.warn("Linking from the sign-in failed: {}", failed.getClass().getSimpleName());
			outcome = new SocialLinkService.PledgeOutcome(null, "failed");
		}
		return new LoginResponse(response.mfaRequired(), response.mfaToken(), response.accessToken(),
				response.refreshToken(), response.expiresIn(), response.user(),
				outcome.refusal() == null ? outcome.provider() : null, outcome.refusal());
	}

	@Operation(summary = "Exchange a refresh token for a new token pair")
	@ApiResponse(responseCode = "200", description = "New token pair issued")
	@ApiResponse(responseCode = "401", description = "Invalid or expired refresh token")
	@SecurityRequirements
	@PostMapping("/refresh")
	public LoginResponse refresh(@RequestBody @jakarta.validation.Valid RefreshRequest request) {
		Jwt jwt;
		try {
			jwt = jwtDecoder.decode(request.refreshToken());
		}
		catch (JwtException ex) {
			throw ApiException.unauthorized("error.auth.invalidRefreshToken");
		}
		if (!TokenService.isRefreshToken(jwt)) {
			throw ApiException.unauthorized("error.auth.notRefreshToken");
		}
		User user = users.findById(jwt.getSubject())
				.orElseThrow(() -> ApiException.unauthorized("error.auth.unknownUser"));
		return toLoginResponse(user, authService.refresh(user, TokenService.sessionId(jwt)));
	}

	@Operation(summary = "Return the currently authenticated user")
	@GetMapping("/me")
	public UserResponse me() {
		return UserResponse.from(currentUser.require(), houseRules.getIfAvailable());
	}

	@PostMapping("/password")
	public Map<String, String> changePassword(
			@RequestBody @jakarta.validation.Valid ChangePasswordRequest request) {
		userService.changePassword(currentUser.require(), request.currentPassword(),
				request.newPassword());
		return Map.of("status", "ok");
	}

	private LoginResponse toLoginResponse(User user, TokenService.TokenPair pair) {
		return new LoginResponse(false, null, pair.accessToken(), pair.refreshToken(),
				pair.expiresInSeconds(), UserResponse.from(user, houseRules.getIfAvailable()));
	}
}
