package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.auth.social.AppleToken;
import com.ahmadre.hinata.auth.social.SocialLinkCode;
import com.ahmadre.hinata.auth.social.SocialLinkPledge;
import com.ahmadre.hinata.auth.social.SocialKey;
import com.ahmadre.hinata.mailingest.IngestConnection;
import com.ahmadre.hinata.notification.ConnectEnrollment;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.user.User;

import java.util.List;

/**
 * The secret fields of the server settings and the other documents OpenFLE encrypts, in one place.
 *
 * <p>The {@link Field#id()} is authenticated with each value, so it may never change
 * once values are stored under it; it does not follow class or field renames.
 */
public final class EncryptedFields {

	/**
	 * One encrypted field.
	 *
	 * @param owner      the class that declares it (for nested settings, the nested class)
	 * @param property   its name in that class, which is also its name in the document
	 * @param collection the collection of the document it is stored in
	 * @param path       its path in that document
	 * @param id         what the value is bound to
	 */
	public record Field(Class<?> owner, String property, String collection, String path, String id) {
	}

	public static final List<Field> ALL = List.of(
			new Field(User.class, "totpSecret", "users", "totpSecret", "user.totpSecret"),
			new Field(User.class, "totpPendingSecret", "users", "totpPendingSecret", "user.totpPendingSecret"),
			settings(ServerSettings.Smtp.class, "smtp", "password"),
			settings(ServerSettings.EmailIngest.class, "emailIngest", "password"),
			settings(ServerSettings.Oidc.class, "oidc", "clientSecret"),
			settings(ServerSettings.OAuth2.class, "oauth2", "clientSecret"),
			settings(ServerSettings.Ldap.class, "ldap", "managerPassword"),
			settings(ServerSettings.GitIntegration.class, "gitIntegration", "githubClientSecret"),
			settings(ServerSettings.GitIntegration.class, "gitIntegration", "gitlabClientSecret"),
			settings(ServerSettings.GitIntegration.class, "gitIntegration", "bitbucketClientSecret"),
			new Field(IngestConnection.class, "password", "ingest_connections", "password", "ingestConnection.password"),
			new Field(ConnectEnrollment.class, "secret", "connect_enrollment", "secret", "connectEnrollment.secret"),
			new Field(SocialKey.class, "pairwiseKey", "social_key", "pairwiseKey", "socialKey.pairwiseKey"),
			new Field(AppleToken.class, "sealed", "social_apple_tokens", "sealed", "socialAppleToken.sealed"),
			new Field(SocialLinkCode.class, "email", "social_link_codes", "email", "socialLinkCode.email"),
			new Field(SocialLinkCode.class, "name", "social_link_codes", "name", "socialLinkCode.name"),
			new Field(SocialLinkCode.class, "appleRefreshToken", "social_link_codes", "appleRefreshToken",
					"socialLinkCode.appleRefreshToken"),
			new Field(SocialLinkPledge.class, "appleRefreshToken", "social_link_pledges", "appleRefreshToken",
					"socialLinkPledge.appleRefreshToken"));

	private EncryptedFields() {
	}

	private static Field settings(Class<?> owner, String section, String property) {
		String path = section + "." + property;
		return new Field(owner, property, "server_settings", path, "settings." + path);
	}
}
