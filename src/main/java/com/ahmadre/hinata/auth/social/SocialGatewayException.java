package com.ahmadre.hinata.auth.social;

/**
 * Connect refused or could not be reached. {@link #code()} is Connect's error without the
 * {@code social_} prefix, such as {@code grant_invalid} or {@code nonce_mismatch}, or
 * {@code unavailable} when there was no usable answer.
 */
public class SocialGatewayException extends RuntimeException {

	public static final String UNAVAILABLE = "unavailable";

	private final String code;

	public SocialGatewayException(String code) {
		super("social sign-in: " + code);
		this.code = code;
	}

	public String code() {
		return code;
	}
}
