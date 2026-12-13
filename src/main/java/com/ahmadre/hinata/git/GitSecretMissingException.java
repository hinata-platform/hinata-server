package com.ahmadre.hinata.git;

import com.ahmadre.hinata.common.ApiException;
import org.springframework.http.HttpStatus;

/**
 * No real Git token secret is configured, so the server refuses to store a Git
 * secret rather than encrypt it under a key from the public source. Set
 * {@code HINATA_GIT_TOKEN_SECRET} (at least 32 characters) or the token secret in
 * the admin area.
 */
public class GitSecretMissingException extends ApiException {

	public GitSecretMissingException() {
		super(HttpStatus.BAD_REQUEST, "error.git.tokenSecretMissing");
	}
}
