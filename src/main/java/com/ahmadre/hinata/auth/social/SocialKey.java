package com.ahmadre.hinata.auth.social;

import com.ahmadre.openfle.mongodb.EncryptedField;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * This server's own key for social sign-in, one document. Connect derives every subject it hands
 * this server from it, so a person keeps the same subject here and no other server can match it.
 * It lives apart from the server settings because the admin area replaces those as a whole.
 *
 * <p>It is made once and never changed: a new key would turn every linked account into a stranger.
 */
@Data
@NoArgsConstructor
@Document("social_key")
public class SocialKey {

	public static final String SINGLETON_ID = "default";

	@Id
	private String id = SINGLETON_ID;

	/** 32 random bytes, base64. */
	@EncryptedField("socialKey.pairwiseKey")
	private String pairwiseKey;

	private long createdAt;

	SocialKey(String pairwiseKey, long createdAt) {
		this.pairwiseKey = pairwiseKey;
		this.createdAt = createdAt;
	}
}
