package com.ahmadre.hinata.auth;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Single source of truth for the local-authentication policy flags. Each flag is
 * resolved DB-over-env: a non-null value on {@link ServerSettings.App} (set by an
 * admin) wins, otherwise the env default from {@link HinataProperties.App}. Used
 * by the login, registration and password-reset flows to gate behaviour and by
 * {@code MetaController} to advertise the effective policy to clients.
 */
@Component
@RequiredArgsConstructor
public class AuthPolicy {

	private final SettingsService settings;
	private final HinataProperties properties;

	/** Local email/password auth (sign-in, sign-up, forgot-password) is enabled. */
	public boolean localAuthEnabled() {
		return localAuthEnabled(app());
	}

	/** Public self-registration is open (only meaningful when local auth is on). */
	public boolean registrationEnabled() {
		return registrationEnabled(app());
	}

	/** A verified self-registration and the first SSO sign-in (HP-23) must be approved by an admin. */
	public boolean requireAdminApproval() {
		return requireAdminApproval(app());
	}

	/** As {@link #localAuthEnabled()}, for [app] as it would be saved. */
	boolean localAuthEnabled(ServerSettings.App app) {
		Boolean override = app == null ? null : app.getLocalAuthEnabled();
		return override != null ? override : properties.getApp().isLocalAuthEnabled();
	}

	boolean registrationEnabled(ServerSettings.App app) {
		Boolean override = app == null ? null : app.getRegistrationEnabled();
		return override != null ? override : properties.getApp().isRegistrationEnabled();
	}

	boolean requireAdminApproval(ServerSettings.App app) {
		Boolean override = app == null ? null : app.getRequireAdminApproval();
		return override != null ? override : properties.getApp().isRequireAdminApproval();
	}

	public void assertLocalAuthEnabled() {
		if (!localAuthEnabled()) {
			throw ApiException.forbidden("error.auth.localAuthDisabled");
		}
	}

	public void assertRegistrationEnabled() {
		assertLocalAuthEnabled();
		if (!registrationEnabled()) {
			throw ApiException.forbidden("error.auth.registrationDisabled");
		}
	}

	private ServerSettings.App app() {
		return settings.current().getApp();
	}
}
