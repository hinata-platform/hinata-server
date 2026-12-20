package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.config.ClientIpResolver;
import com.ahmadre.hinata.user.HouseRules;
import com.ahmadre.hinata.user.User;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Public password-reset JSON API. The reset email links straight to the Flutter
 * app's in-app reset page (see {@code HinataProperties#resetLink}); that page
 * posts to {@code /reset/accept}, which sets the new password, revokes existing
 * sessions and signs the user in ({@link PasswordResetService#complete}); an account with an
 * authenticator gives its code with it. No backend pages are rendered.
 */
@Tag(name = "Auth · Password reset")
@RestController
@RequiredArgsConstructor
public class PasswordResetController {

	private final AuthService authService;
	private final ClientIpResolver clientIpResolver;
	private final PasswordResetService passwordResetService;
	private final ObjectProvider<HouseRules> houseRules;

	public record RequestReset(@NotBlank @Email String email) {
	}

	/** [code]: for an account with an authenticator, its code or a recovery code. */
	public record AcceptRequest(@NotBlank String token, @NotBlank String password, String code) {
	}

	@Operation(summary = "Request a password-reset email (forgot password)")
	@SecurityRequirements
	@ResponseStatus(HttpStatus.ACCEPTED)
	@PostMapping("/api/v1/auth/reset/request")
	public Map<String, String> request(@RequestBody @Valid RequestReset body) {
		// Always 202, whether or not the address maps to a usable local account,
		// so the endpoint can't be used to probe which emails are registered.
		passwordResetService.requestByEmail(body.email());
		return Map.of("status", "reset_requested");
	}

	@Operation(summary = "Set a new password from a reset link and sign in",
			description = "Takes `token` and `password`, and for an account with an authenticator `code` (a code "
					+ "from the authenticator or a recovery code). Without it 400 "
					+ "`error.me.passwordResetCodeRequired`, a wrong one 403 `error.me.passwordResetCodeInvalid`, "
					+ "too many 429 `error.auth.tooManyAttempts`; nothing changes until it holds. Then the "
					+ "password is set, every session ends and the answer is a token pair, or the sign-in "
					+ "refusal for a suspended account.")
	@SecurityRequirements
	@PostMapping("/api/v1/auth/reset/accept")
	public AuthController.LoginResponse accept(@RequestBody @Valid AcceptRequest request,
			HttpServletRequest http) {
		User saved = passwordResetService.complete(request.token(), request.password(), request.code());
		// The new password is set, but only who may sign in is signed in: a person suspended after
		// asking for the link gets the refusal a sign-in gets (HIN-172).
		SignInRefusal.of(saved).ifPresent(refusal -> {
			throw refusal.refuse(saved);
		});
		TokenService.TokenPair pair = authService.issueWithSession(saved,
				clientIpResolver.resolve(http), http.getHeader("User-Agent"));
		return new AuthController.LoginResponse(false, null, pair.accessToken(), pair.refreshToken(),
				pair.expiresInSeconds(), AuthController.UserResponse.from(saved, houseRules.getIfAvailable()));
	}
}
