package com.ahmadre.hinata.auth.social;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * What the browser path brings back when it was started to link Apple or Google from inside an
 * account (SPEC 6.7 point 2): the checked profile, behind a single-use code bound to the starting
 * app's challenge. Nothing is bound here; the signed-in app does that with the code and its
 * verifier.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document("social_link_codes")
public class SocialLinkCode {

	@Id
	private String code;

	private String challenge;

	private String provider;
	private String issuer;
	private String subject;
	private String email;
	private boolean emailVerified;
	private boolean privateRelay;
	private String name;
	private String hostedDomain;
	/** Sealed by Connect; only Connect can use it. */
	private String appleRefreshToken;
	private String appleClientId;

	@Indexed(expireAfter = "120s")
	private Instant createdAt;

	SocialProfile profile() {
		return new SocialProfile(provider, issuer, subject, email, emailVerified, privateRelay, name, hostedDomain,
				appleRefreshToken, appleClientId);
	}
}
