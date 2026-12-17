package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.auth.AuthController;
import com.ahmadre.hinata.auth.Invitations;
import com.ahmadre.hinata.auth.SignInRefusal;
import com.ahmadre.hinata.auth.SignInRefusedException;
import com.ahmadre.hinata.auth.sso.SsoHandoffService;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.config.ClientIpResolver;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.notification.GatewayService;
import com.ahmadre.hinata.user.HouseRules;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

/**
 * The browser path of sign-in with Apple and Google (SPEC 6.2, 6.7). The start hands the browser
 * to Connect with a {@code state} that names a {@link SocialFlow} and is signed by this server;
 * Connect sends it back to the callback with a one-time grant, which is redeemed for the checked
 * profile. The app gets a single-use code bound to the challenge it started with, exactly as after
 * an SSO sign-in, and redeems it at {@code /api/v1/auth/sso/exchange}.
 *
 * <p>The callback uses its flow up before it looks at anything else, so a reload, the back button
 * or an error from Connect leaves nothing to try again with.
 */
@Tag(name = "Auth")
@RestController
@RequestMapping("/api/v1/auth/social")
public class SocialController {

	private static final Logger log = LoggerFactory.getLogger(SocialController.class);
	private static final SecureRandom RANDOM = new SecureRandom();

	private final SocialVerification verification;
	private final SocialKeys keys;
	private final SocialGateway socialGateway;
	private final GatewayService connect;
	private final SocialSignIn signIn;
	private final SsoHandoffService handoff;
	private final SocialLinkCodes linkCodes;
	private final Invitations invitations;
	private final UserRepository users;
	private final MongoTemplate mongo;
	private final HinataProperties properties;
	private final ClientIpResolver clientIp;
	private final SocialNonces nonces;
	private final ObjectProvider<HouseRules> houseRules;

	public SocialController(SocialVerification verification, SocialKeys keys, SocialGateway socialGateway,
			GatewayService connect, SocialSignIn signIn, SsoHandoffService handoff, SocialLinkCodes linkCodes,
			Invitations invitations, UserRepository users, MongoTemplate mongo, HinataProperties properties,
			ClientIpResolver clientIp, SocialNonces nonces, ObjectProvider<HouseRules> houseRules) {
		this.verification = verification;
		this.keys = keys;
		this.socialGateway = socialGateway;
		this.connect = connect;
		this.signIn = signIn;
		this.handoff = handoff;
		this.linkCodes = linkCodes;
		this.invitations = invitations;
		this.users = users;
		this.mongo = mongo;
		this.properties = properties;
		this.clientIp = clientIp;
		this.nonces = nonces;
		this.houseRules = houseRules;
	}

	@Operation(summary = "Start a sign-in with Apple or Google in the browser",
			description = "Redirects to Hinata Connect. `challenge` (required) is the S256 challenge of a "
					+ "verifier only the starting app holds; the code that comes back is redeemed with it at "
					+ "`/api/v1/auth/sso/exchange`. Web clients pass `return=<origin>` (a configured CORS "
					+ "origin). `invite=<token>` completes that invitation; `link=1` starts linking from "
					+ "inside an account. 409 `error.social.notOffered` when this server does not offer the "
					+ "provider. No authentication required.")
	@SecurityRequirements
	@GetMapping("/{provider}/start")
	public void start(@PathVariable String provider,
			@RequestParam(required = false) String challenge,
			@RequestParam(name = "return", required = false) String returnOrigin,
			@RequestParam(required = false) String invite,
			@RequestParam(required = false) String link,
			HttpServletResponse response) throws IOException {
		if (!SocialVerification.PROVIDERS.contains(provider)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "error.sso.unknownProvider");
		}
		if (!SsoHandoffService.isChallenge(challenge)) {
			throw ApiException.badRequest("error.validationFailed");
		}
		String origin = returnOrigin == null || returnOrigin.isBlank() ? null : validatedOrigin(returnOrigin);
		verification.requireOffered(provider);
		// Read once: an enrolment removed since the check above is refused like one never made.
		GatewayService.Credentials credentials = connect.credentials().orElseThrow(() -> ApiException.refusal(
				HttpStatus.CONFLICT, "error.social.notOffered", Map.of("provider", provider)));
		User invited = invite == null || invite.isBlank() ? null : invitations.resolve(invite);
		SocialFlow flow = mongo.insert(SocialFlow.builder()
				.id(randomId())
				.provider(provider)
				.challenge(challenge)
				.returnOrigin(origin)
				.invitedUserId(invited == null ? null : invited.getId())
				.inviteTokenHash(invited == null ? null : invited.getInviteTokenHash())
				.link("1".equals(link) || "true".equalsIgnoreCase(link))
				.createdAt(Instant.now())
				.build());
		response.setHeader("Cache-Control", "no-store");
		response.sendRedirect(connect.baseUrl() + "/social/" + provider + "/authorize?sid="
				+ encode(credentials.serverId()) + "&state=" + encode(keys.sign(flow.getId())));
	}

	@Operation(summary = "Return from Hinata Connect after a sign-in with Apple or Google",
			description = "Connect's redirect target. Redeems the one-time `grant` and sends the browser back "
					+ "to the app that started the sign-in: `/auth-callback?code=…` (web) or "
					+ "`<scheme>://auth-callback?code=…` (native), with `&link=1` for a link started from an "
					+ "account. Failures go to `/login?ssoError=<code>` or `<scheme>://auth-callback?error=<code>` "
					+ "(`/auth-callback?error=<code>&link=1` on the web for a link). Every way back carries "
					+ "`iss`, this server's origin. No authentication required.")
	@SecurityRequirements
	@GetMapping("/callback")
	public void callback(@RequestParam(required = false) String grant,
			@RequestParam(required = false) String error,
			@RequestParam(required = false) String state,
			HttpServletRequest request, HttpServletResponse response) throws IOException {
		response.setHeader("Cache-Control", "no-store");
		String flowId = keys.verify(state).orElse(null);
		if (flowId == null) {
			failed(response, null, "invalidState");
			return;
		}
		Instant now = Instant.now();
		SocialFlow flow = mongo.findAndModify(
				Query.query(Criteria.where("_id").is(flowId).and("usedAt").is(null)),
				Update.update("usedAt", now), FindAndModifyOptions.options().returnNew(true), SocialFlow.class);
		if (flow == null) {
			failed(response, mongo.findById(flowId, SocialFlow.class), "invalidState");
			return;
		}
		if (flow.expiredAt(now)) {
			failed(response, flow, "expired");
			return;
		}
		if (error != null && !error.isBlank()) {
			failed(response, flow, appError(error));
			return;
		}
		if (grant == null || grant.isBlank()) {
			failed(response, flow, "socialFailed");
			return;
		}
		// Switched off, or withdrawn by Connect, while the person was at Apple or Google.
		if (!verification.isOffered(flow.getProvider())) {
			failed(response, flow, "notOffered");
			return;
		}
		try {
			complete(flow, grant, request, response);
		} catch (RuntimeException ex) {
			// Never a stack trace page in the person's browser: back into the app with a code.
			log.warn("Social sign-in failed: {}", ex.getClass().getSimpleName());
			failed(response, flow, "socialFailed");
		}
	}

	private void complete(SocialFlow flow, String grant, HttpServletRequest request, HttpServletResponse response)
			throws IOException {
		SocialProfile profile;
		try {
			profile = socialGateway.redeem(grant);
		} catch (SocialGatewayException ex) {
			log.info("Social sign-in: Connect refused the grant ({})", ex.code());
			failed(response, flow, ex.onConnectsSide() || SocialGatewayException.RATE_LIMITED.equals(ex.code())
					|| "provider_error".equals(ex.code()) ? "socialUnavailable" : "socialFailed");
			return;
		}
		if (!flow.getProvider().equals(profile.provider())) {
			failed(response, flow, "socialFailed");
			return;
		}
		if (flow.isLink()) {
			back(response, flow, "auth-callback?code=" + encode(linkCodes.issue(profile, flow.getChallenge()))
					+ "&link=1", null);
			return;
		}
		// The first sign-in makes the account in the browser's language, as the locale resolver read it.
		SocialSignIn.Result result;
		try {
			result = signIn.signIn(profile, invitationOf(flow), flow.getChallenge(), clientIp.resolve(request),
					request.getHeader("User-Agent"));
		} catch (SocialLinkOffered offer) {
			// The reason stays the one older apps know; what can be done about it rides along.
			back(response, flow, null, offer.refusal().reason(), offer.pledge() != null
					? "&linkPledge=" + encode(offer.pledge()) + "&linkProvider=" + encode(flow.getProvider())
					: "&linkBlocked=" + encode(offer.blockerReason()) + "&linkProvider=" + encode(flow.getProvider()));
			return;
		} catch (SignInRefusedException refused) {
			failed(response, flow, refused.refusal().reason());
			return;
		}
		String code = result.mfaToken() != null ? handoff.issueMfa(result.mfaToken(), flow.getChallenge())
				: handoff.issue(result.tokens(), flow.getChallenge());
		back(response, flow, "auth-callback?code=" + encode(code), null);
	}

	/** A nonce for the ID token the app is about to ask Apple or Google for, before it is bound. */
	public record NonceResponse(String nonce) {
	}

	/**
	 * What the app got from Apple's or Google's own sheet. [authorizationCode] is Apple's, required
	 * there: with it Connect gets the token that revokes the sign-in when the account is deleted.
	 * [name] is the one Apple sends with the first sign-in only, unchecked. [linkChallenge] is the
	 * S256 challenge of a verifier the app keeps: a link offered for an existing account is bound
	 * to it, and without it none is offered (HP-71).
	 */
	public record NativeRequest(@NotBlank @Size(max = 8192) String idToken, @Size(max = 2048) String authorizationCode,
			@NotBlank @Size(max = 128) String nonce, @Size(max = 400) String name, @Size(max = 512) String invite,
			@Size(max = 64) String linkChallenge) {

		public NativeRequest(String idToken, String authorizationCode, String nonce, String name, String invite) {
			this(idToken, authorizationCode, nonce, name, invite, null);
		}
	}

	@Operation(summary = "Get a nonce for a native sign-in with Apple or Google",
			description = "Valid for five minutes, once, for this provider. The app hands Apple's or Google's sheet "
					+ "not this value but `base64url(SHA-256(nonce + \"|\" + origin))` without padding, where "
					+ "origin is `scheme://host[:port]` of the server it talks to, lower case, without a default "
					+ "port; the ID token must carry that, and `/native` takes the nonce itself. 409 "
					+ "`error.social.notOffered` when this server does not offer the provider. No authentication "
					+ "required.")
	@SecurityRequirements
	@PostMapping("/{provider}/nonce")
	public NonceResponse nonce(@PathVariable String provider) {
		verification.requireOffered(provider);
		return new NonceResponse(nonces.issue(provider));
	}

	@Operation(summary = "Sign in with an ID token from Apple's or Google's own sheet",
			description = "Answers like `/api/v1/auth/login`: the token pair, or `mfaRequired` with the `mfaToken` "
					+ "for `/api/v1/auth/2fa`. 400 `error.social.invalidNonce` for a nonce this server did not "
					+ "issue, or issued for another provider, used or expired; 400 `error.social.failed` with "
					+ "`details.reason` when Connect refuses the token; 503 `error.social.unavailable` when Connect "
					+ "cannot be asked, 429 when it is asked too often; 403 with "
					+ "`details.code` naming why the account may not come in. Where the address belongs to an account "
					+ "this sign-in is not linked to and the request carried `linkChallenge`, `details.linkPledge` "
					+ "carries a code for `/api/v1/auth/login`, sent there with `linkVerifier`, that links the "
					+ "provider once that account has signed in, second step included; where no link can be offered, `details.link` says why (`linkNotAllowed`, `confirmationUnavailable`). No "
					+ "authentication required.")
	@SecurityRequirements
	@PostMapping("/{provider}/native")
	public AuthController.LoginResponse signInNatively(@PathVariable String provider,
			@RequestBody @Valid NativeRequest body, HttpServletRequest request) {
		verification.requireOffered(provider);
		User invitation = body.invite() == null || body.invite().isBlank() ? null : invitations.resolve(body.invite());
		SocialProfile profile = verification.checked(provider, body.idToken(), body.authorizationCode(),
				body.nonce(), body.name());
		SocialSignIn.Result result;
		try {
			result = signIn.signIn(profile, invitation, body.linkChallenge(), clientIp.resolve(request),
					request.getHeader("User-Agent"));
		} catch (SignInRefusedException refused) {
			throw refusalOf(refused);
		}
		if (result.mfaToken() != null) {
			return new AuthController.LoginResponse(true, result.mfaToken(), null, null, null, null);
		}
		return new AuthController.LoginResponse(false, null, result.tokens().accessToken(),
				result.tokens().refreshToken(), result.tokens().expiresInSeconds(),
				AuthController.UserResponse.from(result.user(), houseRules.getIfAvailable()));
	}

	/** A refused sign-in with its reason for the app, as the browser path sends it. */
	private static ApiException refusalOf(SignInRefusedException refused) {
		SignInRefusal refusal = refused.refusal();
		if (refused instanceof SocialLinkOffered offer) {
			// The address is the account's: its owner may link after signing in with its own
			// factors, carrying the pledge, or is told why that cannot link anything (HP-71).
			return offer.pledge() != null
					? new ApiException(HttpStatus.FORBIDDEN, refusal.messageKey(),
							Map.of("code", refusal.reason(), "linkPledge", offer.pledge()))
					: new ApiException(HttpStatus.FORBIDDEN, offer.blocker(),
							Map.of("code", refusal.reason(), "link", offer.blockerReason()));
		}
		if (refusal == SignInRefusal.ACCOUNT_SUSPENDED && refused.account() != null) {
			return refusal.refuse(refused.account());
		}
		return new ApiException(HttpStatus.FORBIDDEN, refusal.messageKey(), Map.of("code", refusal.reason()));
	}

	/** The invitation the flow started from, if it is still the one it was then and still open. */
	private User invitationOf(SocialFlow flow) {
		if (flow.getInvitedUserId() == null) {
			return null;
		}
		return users.findById(flow.getInvitedUserId())
				.filter(user -> user.isInvitePending() && user.getInviteTokenHash() != null
						&& user.getInviteTokenHash().equals(flow.getInviteTokenHash())
						&& user.getInviteExpiresAt() != null && user.getInviteExpiresAt().isAfter(Instant.now()))
				.orElse(null);
	}

	/** Connect's word for what went wrong, as the apps know it: a code from a fixed list. */
	private static String appError(String error) {
		return switch (error) {
			case "cancelled" -> "cancelled";
			case "forbidden" -> "forbidden";
			case "unavailable" -> "socialUnavailable";
			default -> "socialFailed";
		};
	}

	private void failed(HttpServletResponse response, SocialFlow flow, String error) throws IOException {
		back(response, flow, null, error, "");
	}

	private void back(HttpServletResponse response, SocialFlow flow, String pathAndQuery, String error)
			throws IOException {
		back(response, flow, pathAndQuery, error, "");
	}

	/**
	 * Back into the app that started [flow]: its web origin or its deep link, with [pathAndQuery]
	 * after a success or [error] otherwise, and always {@code iss}, this server's origin. Without a
	 * flow to ask, the native app's deep link. A refusal that offers a link goes to the web app's
	 * callback too, where the sign-in it started takes the pledge with its verifier.
	 */
	private void back(HttpServletResponse response, SocialFlow flow, String pathAndQuery, String error,
			String errorExtra) throws IOException {
		String origin = flow == null ? null : flow.getReturnOrigin();
		boolean link = flow != null && flow.isLink();
		boolean pledged = errorExtra.startsWith("&linkPledge=");
		String target;
		if (error != null) {
			String query = "?error=" + encode(error) + (link ? "&link=1" : "") + errorExtra;
			target = origin != null
					? origin + (link || pledged ? "/auth-callback" + query
							: "/login?ssoError=" + encode(error) + errorExtra)
					: properties.getApp().getCallbackScheme() + "://auth-callback" + query;
		} else {
			target = origin != null ? origin + "/" + pathAndQuery
					: properties.getApp().getCallbackScheme() + "://" + pathAndQuery;
		}
		// Which server this answer is from (RFC 9207): the app takes it only from the one it started at.
		response.sendRedirect(target + (target.contains("?") ? "&" : "?") + "iss=" + encode(verification.origin()));
	}

	private String validatedOrigin(String candidate) {
		URI uri;
		try {
			uri = URI.create(candidate.trim());
		} catch (IllegalArgumentException ex) {
			throw ApiException.badRequest("error.sso.invalidReturnOrigin");
		}
		String origin = uri.getScheme() + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
		if (!properties.getCors().getAllowedOrigins().contains(origin)) {
			throw ApiException.badRequest("error.sso.originNotAllowed");
		}
		return origin;
	}

	private static String randomId() {
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
}
