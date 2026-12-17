package com.ahmadre.hinata.me;

import com.ahmadre.hinata.auth.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Sign-in with Apple and Google from inside one's own account (HP-24, SPEC 6.5). */
@Tag(name = "Me")
@RestController
@RequestMapping("/api/v1/me/social")
public class SocialLinkController {

	private final SocialLinkService links;
	private final CurrentUser currentUser;

	public SocialLinkController(SocialLinkService links, CurrentUser currentUser) {
		this.links = links;
		this.currentUser = currentUser;
	}

	public record NativeLinkRequest(@NotBlank @Size(max = 8192) String idToken,
			@Size(max = 2048) String authorizationCode, @NotBlank @Size(max = 128) String nonce,
			@Size(max = 400) String name, @Size(max = 1024) String password, @Size(max = 64) String totpCode) {
	}

	public record CompleteLinkRequest(@NotBlank @Size(max = 256) String code,
			@NotBlank @Size(max = 256) String verifier, @Size(max = 1024) String password,
			@Size(max = 64) String totpCode) {
	}

	@Operation(summary = "My links to Apple and Google",
			description = "The providers this account is linked to, whether it has a password (without one, the "
					+ "last link cannot be removed), and the providers it could link now.")
	@GetMapping
	public SocialLinkService.Status status() {
		return links.status(currentUser.require());
	}

	@Operation(summary = "Link Apple or Google with a token from the app's own sheet",
			description = "Takes a nonce from `/api/v1/auth/social/{provider}/nonce` and the ID token like the "
					+ "native sign-in, plus `password`, or for an account without one `totpCode` (a code "
					+ "from the authenticator or a recovery code; only an authenticator set up before this "
					+ "session began counts). 400 `error.social.confirmationRequired` with `details.methods` "
					+ "(`password` or `totp`) when it is missing; 403 `error.social.confirmationFailed` when it "
					+ "is wrong, 429 `error.auth.tooManyAttempts` after too many; 409 "
					+ "`error.social.confirmationUnavailable` when the account can confirm neither way; "
					+ "403 `error.social.linkNotAllowed` for an SSO account; 409 `error.social.alreadyLinked` or "
					+ "`error.social.linkedElsewhere`; otherwise as the native sign-in.")
	@PostMapping("/{provider}")
	public SocialLinkService.Status link(@PathVariable String provider, @RequestBody @Valid NativeLinkRequest body) {
		return links.linkNatively(currentUser.require(), provider,
				new SocialLinkService.NativeToken(body.idToken(), body.authorizationCode(), body.nonce(), body.name()),
				new AccountConfirmation.Confirmation(body.password(), body.totpCode(), currentUser.currentSessionId()));
	}

	@Operation(summary = "Complete a link started in the browser",
			description = "Redeems the code a browser sign-in started with `link=1` came back with "
					+ "(`auth-callback?code=…&link=1`), with the verifier of its challenge and the confirmation "
					+ "as for the native link. 400 `error.social.linkCodeInvalid` for a code that is unknown, "
					+ "used, expired or not this verifier's.")
	@PostMapping("/link/complete")
	public SocialLinkService.Status complete(@RequestBody @Valid CompleteLinkRequest body) {
		return links.completeLink(currentUser.require(), body.code(), body.verifier(),
				new AccountConfirmation.Confirmation(body.password(), body.totpCode(), currentUser.currentSessionId()));
	}

	@Operation(summary = "Remove the link to Apple or Google",
			description = "Apple is asked to forget the grant. 409 `error.social.lastWayIn` when the account has "
					+ "no password and no other link; 404 `error.social.notLinked`.")
	@DeleteMapping("/{provider}")
	public SocialLinkService.Status unlink(@PathVariable String provider) {
		return links.unlink(currentUser.require(), provider);
	}
}
