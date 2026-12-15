package com.ahmadre.hinata.auth.social;

/**
 * What Connect reports about a person after a social sign-in. {@code subject} is already
 * pairwise for this server; {@code appleRefreshToken} is sealed by Connect and only Connect can
 * use it, to revoke the sign-in when the account is deleted.
 */
public record SocialProfile(String provider, String issuer, String subject, String email,
		boolean emailVerified, boolean privateRelay, String name, String hostedDomain,
		String appleRefreshToken, String appleClientId) {
}
