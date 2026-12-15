package com.ahmadre.hinata.auth.social;

/**
 * Connect refused or could not be reached. {@link #code()} is Connect's error without the
 * {@code social_} prefix, such as {@code grant_invalid} or {@code nonce_mismatch}, or
 * {@code unavailable} when there was no usable answer.
 */
public class SocialGatewayException extends RuntimeException {

	public static final String UNAVAILABLE = "unavailable";
	/** Connect did not accept this server's credentials: a fault on this side, not the person's. */
	public static final String UNAUTHORIZED = "unauthorized";
	/** Connect does not serve this server now, such as while its domain is not verified. */
	public static final String FORBIDDEN = "forbidden";
	public static final String RATE_LIMITED = "rate_limited";

	/** Whether the person can do nothing about it: Connect is down, or does not serve this server. */
	public boolean onConnectsSide() {
		return UNAVAILABLE.equals(code) || UNAUTHORIZED.equals(code) || FORBIDDEN.equals(code);
	}

	private final String code;

	public SocialGatewayException(String code) {
		super("social sign-in: " + code);
		this.code = code;
	}

	public String code() {
		return code;
	}
}
