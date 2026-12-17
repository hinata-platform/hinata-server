package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/** Issues short-lived access tokens and long-lived refresh tokens (HS512). */
@Service
public class TokenService {

	public static final String CLAIM_ROLES = "roles";
	public static final String CLAIM_TYPE = "type";
	public static final String CLAIM_SID = "sid";
	public static final String TYPE_ACCESS = "access";
	public static final String TYPE_REFRESH = "refresh";
	public static final String TYPE_MFA = "mfa";
	/** On a 2FA challenge: whether the first step was the account's own password. */
	static final String CLAIM_PASSWORD = "pwd";
	public static final String TYPE_DOWNLOAD = "download";
	public static final String CLAIM_PURPOSE = "purpose";
	public static final String PURPOSE_DATA_EXPORT = "data-export";
	/** An MCP OAuth 2.1 access token (Phase 2): scoped, session-less, audience-bound. */
	public static final String TYPE_MCP = "mcp";
	public static final String CLAIM_SCOPE = "scope";
	public static final String CLAIM_CLIENT_ID = "client_id";

	private final JwtEncoder encoder;
	private final HinataProperties properties;
	private final SecurityPolicy securityPolicy;

	public TokenService(JwtEncoder encoder, HinataProperties properties,
			SecurityPolicy securityPolicy) {
		this.encoder = encoder;
		this.properties = properties;
		this.securityPolicy = securityPolicy;
	}

	public record TokenPair(String accessToken, String refreshToken, long expiresInSeconds) {
	}

	public TokenPair issue(User user) {
		return issue(user, null);
	}

	/**
	 * Issues a token pair carrying {@code sessionId} as the {@code sid} claim, so
	 * the device's session can be tracked and revoked. A null session id keeps
	 * the token session-less (legacy / service tokens).
	 */
	public TokenPair issue(User user, String sessionId) {
		// Access token stays a short env-driven rotation; the refresh token carries
		// the session lifetime, which the admin "Session policy" (SecurityPolicy,
		// DB-over-env) is the source of truth for.
		long accessSeconds = properties.getJwt().getAccessTokenSeconds();
		return new TokenPair(
				encode(user, TYPE_ACCESS, accessSeconds, sessionId),
				encode(user, TYPE_REFRESH, securityPolicy.sessionLifetimeSeconds(), sessionId),
				accessSeconds);
	}

	/**
	 * A short-lived token proving the first step was accepted, pending a 2FA code. [password]: the
	 * first step was the account's own password, not a directory or Apple or Google.
	 */
	public String issueMfaChallenge(User user, boolean password) {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.issuer(properties.getBaseUrl())
				.subject(user.getId())
				.issuedAt(now)
				.expiresAt(now.plusSeconds(300))
				.claim(CLAIM_TYPE, TYPE_MFA)
				.claim(CLAIM_PASSWORD, password)
				.build();
		return encoder.encode(JwtEncoderParameters.from(
				JwsHeader.with(MacAlgorithm.HS512).build(), claims)).getTokenValue();
	}

	/**
	 * A short-lived, signed token authorising an unauthenticated browser GET of a
	 * download link (e.g. the GDPR data export e-mailed to the user). Carries no
	 * roles, so it cannot be replayed against the regular API.
	 */
	public String issueDownloadToken(User user, String purpose, long ttlSeconds) {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.issuer(properties.getBaseUrl())
				.subject(user.getId())
				.issuedAt(now)
				.expiresAt(now.plusSeconds(ttlSeconds))
				.claim(CLAIM_TYPE, TYPE_DOWNLOAD)
				.claim(CLAIM_PURPOSE, purpose)
				.build();
		return encoder.encode(JwtEncoderParameters.from(
				JwsHeader.with(MacAlgorithm.HS512).build(), claims)).getTokenValue();
	}

	/**
	 * Issues an MCP OAuth 2.1 access token: session-less (no {@code sid}), scoped
	 * (space-delimited {@code scope} claim → {@code SCOPE_*} authorities on the
	 * /mcp chain), and audience-bound to the MCP {@code resource} (RFC 8707). The
	 * client never inspects it — it is validated by this same server.
	 */
	public String issueMcpAccessToken(String userId, String clientId,
			Collection<String> scopes, String resource, long ttlSeconds) {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.issuer(properties.getBaseUrl())
				.subject(userId)
				.audience(List.of(resource))
				.issuedAt(now)
				.expiresAt(now.plusSeconds(ttlSeconds))
				.claim(CLAIM_TYPE, TYPE_MCP)
				.claim(CLAIM_SCOPE, String.join(" ", scopes))
				.claim(CLAIM_CLIENT_ID, clientId)
				.build();
		return encoder.encode(JwtEncoderParameters.from(
				JwsHeader.with(MacAlgorithm.HS512).build(), claims)).getTokenValue();
	}

	/** True when {@code jwt} is a download token minted for the given purpose. */
	public static boolean isDownloadToken(Jwt jwt, String purpose) {
		return TYPE_DOWNLOAD.equals(jwt.getClaimAsString(CLAIM_TYPE))
				&& purpose.equals(jwt.getClaimAsString(CLAIM_PURPOSE));
	}

	private String encode(User user, String type, long ttlSeconds, String sessionId) {
		Instant now = Instant.now();
		JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
				.issuer(properties.getBaseUrl())
				.subject(user.getId())
				.issuedAt(now)
				.expiresAt(now.plusSeconds(ttlSeconds))
				.claim(CLAIM_TYPE, type)
				.claim("username", user.getUsername())
				.claim(CLAIM_ROLES, user.getRoles().stream().map(Role::name).collect(Collectors.toList()));
		if (sessionId != null) claims.claim(CLAIM_SID, sessionId);
		JwsHeader header = JwsHeader.with(MacAlgorithm.HS512).build();
		return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
	}

	public static boolean isRefreshToken(Jwt jwt) {
		return TYPE_REFRESH.equals(jwt.getClaimAsString(CLAIM_TYPE));
	}

	public static boolean isMfaToken(Jwt jwt) {
		return TYPE_MFA.equals(jwt.getClaimAsString(CLAIM_TYPE));
	}

	/** Whether the 2FA challenge [jwt] followed the account's own password. */
	public static boolean followsPassword(Jwt jwt) {
		return Boolean.TRUE.equals(jwt.getClaimAsBoolean(CLAIM_PASSWORD));
	}

	public static String sessionId(Jwt jwt) {
		return jwt.getClaimAsString(CLAIM_SID);
	}
}
