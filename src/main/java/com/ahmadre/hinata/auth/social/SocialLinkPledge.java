package com.ahmadre.hinata.auth.social;

import com.ahmadre.openfle.mongodb.EncryptedField;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * A pledge to link Apple or Google to an account that already has the address they sent (HP-71):
 * made when such a sign-in is refused, kept until the account's owner signs in with the account's
 * own factors, on the device that started it. Only the code's hash is stored. The pledge names the account and the provider's
 * subject; Apple's sealed grant rides along, encrypted, so the account can let go of Apple later.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document("social_link_pledges")
public class SocialLinkPledge {

	/** SHA-256 of the code, base64url. */
	@Id
	private String hash;

	private String accountId;

	/**
	 * The S256 challenge of the app that started the refused sign-in. Only the verifier behind it
	 * takes the pledge back, so a code that reaches another device links nothing.
	 */
	private String challenge;

	private String provider;
	private String issuer;
	private String subject;
	/** Sealed by Connect; only Connect can use it. */
	@EncryptedField("socialLinkPledge.appleRefreshToken")
	private String appleRefreshToken;
	private String appleClientId;

	/**
	 * When it was made. It counts for ten minutes; the sweep lets go of Apple's grant after that,
	 * and the index removes what the sweep missed.
	 */
	@Indexed(expireAfter = "1d")
	private Instant createdAt;

	public SocialProfile profile() {
		return new SocialProfile(provider, issuer, subject, null, true, false, null, null, appleRefreshToken,
				appleClientId);
	}
}
