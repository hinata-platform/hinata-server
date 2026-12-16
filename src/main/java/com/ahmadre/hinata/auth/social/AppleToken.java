package com.ahmadre.hinata.auth.social;

import com.ahmadre.openfle.mongodb.EncryptedField;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * An account's grant at Apple, sealed by Connect, kept so the account can let go of Apple when it
 * is deleted or unlinked (App Store Review Guideline 5.1.1(v)). Only Connect can open it; this
 * server hands it back to Connect's revoke and to nothing else. One per account and Apple client.
 */
@Data
@NoArgsConstructor
@Document("social_apple_tokens")
@CompoundIndex(name = "user_client", def = "{'userId': 1, 'clientId': 1}", unique = true)
public class AppleToken {

	@Id
	private String id;

	private String userId;

	/** The Apple client the grant was made for: the app, or the web's Services ID. */
	private String clientId;

	@EncryptedField("socialAppleToken.sealed")
	private String sealed;

	private Instant createdAt;

	AppleToken(String userId, String clientId, String sealed, Instant createdAt) {
		this.userId = userId;
		this.clientId = clientId;
		this.sealed = sealed;
		this.createdAt = createdAt;
	}
}
