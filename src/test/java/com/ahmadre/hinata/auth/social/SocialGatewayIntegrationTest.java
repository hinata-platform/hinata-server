package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.notification.ConnectEnrollments;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The server's side of the Connect contract for social sign-in: what it sends to {@code redeem},
 * {@code verify}, {@code revoke} and {@code /register/status}, and what it makes of the answers.
 */
class SocialGatewayIntegrationTest extends SocialIntegrationSupport {

	private static final String PROFILE = """
			{"provider":"apple","issuer":"https://appleid.apple.com","subject":"pw-1","email":"a@privaterelay.appleid.com",
			"emailVerified":true,"privateRelay":true,"name":"Ada","hostedDomain":null,
			"appleRefreshToken":"v1.sealed","appleClientId":"com.ahmadre.hinata.signin"}""";

	@Autowired
	SocialKeys keys;

	@Test
	void redeemSendsTheGrantAndTheKeyAndReadsTheProfile() {
		CONNECT.answer("/social/redeem", 200, PROFILE);

		SocialProfile profile = socialGateway.redeem("grant-1");

		assertThat(profile).isEqualTo(new SocialProfile("apple", "https://appleid.apple.com", "pw-1",
				"a@privaterelay.appleid.com", true, true, "Ada", null, "v1.sealed", "com.ahmadre.hinata.signin"));
		FakeConnect.Request sent = CONNECT.requests("/social/redeem").getFirst();
		assertThat(sent.serverId()).isEqualTo(ConnectEnrollments.SERVER_ID);
		assertThat(sent.serverSecret()).isEqualTo(ConnectEnrollments.SERVER_SECRET);
		assertThat(sent.body()).contains("\"grant\":\"grant-1\"").contains("\"pairwiseKey\":\"" + keys.pairwiseKey() + "\"");
	}

	@Test
	void verifySendsWhatTheAppHandedIn() {
		CONNECT.answer("/social/verify", 200, PROFILE);

		socialGateway.verify("apple", "id.token.value", "nonce-1", "auth-code", "Ada Lovelace");

		assertThat(CONNECT.requests("/social/verify").getFirst().body())
				.contains("\"provider\":\"apple\"").contains("\"idToken\":\"id.token.value\"")
				.contains("\"nonce\":\"nonce-1\"").contains("\"authorizationCode\":\"auth-code\"")
				.contains("\"name\":\"Ada Lovelace\"").contains("\"pairwiseKey\":\"" + keys.pairwiseKey() + "\"");
	}

	@Test
	void revokeSendsTheSealedTokenWithTheKey() {
		CONNECT.answer("/social/apple/revoke", 204, null);

		socialGateway.revoke("v1.sealed");

		assertThat(CONNECT.requests("/social/apple/revoke").getFirst().body())
				.contains("\"appleRefreshToken\":\"v1.sealed\"").contains("\"pairwiseKey\":\"" + keys.pairwiseKey() + "\"");
	}

	@Test
	void theGatewaysErrorsBecomeCodes() {
		CONNECT.answer("/social/redeem", 400, "{\"error\":\"social_grant_invalid\"}");
		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo("grant_invalid"));

		CONNECT.answer("/social/redeem", 502, "{\"error\":\"social_provider_error\"}");
		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo("provider_error"));

		CONNECT.answer("/social/redeem", 500, "oops");
		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo("unavailable"));
	}

	@Test
	void aGatewayThatDoesNotAnswerInTimeIsUnavailable() {
		CONNECT.answer("/social/redeem", 200, PROFILE);
		CONNECT.delay(socialGateway.timeout().toMillis() + 1_000);

		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo("unavailable"));
	}

	@Test
	void withoutAnEnrolmentNothingIsSent() {
		ConnectEnrollments.remove(gateway, enrollments);

		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo("unavailable"));
		assertThat(CONNECT.requests("/social/redeem")).isEmpty();
	}

	@Test
	void theStatusAsksForTheSenderDomainAndKeepsTheAnswer() {
		assertThat(socialGateway.status()).isEqualTo(new SocialGateway.Status(true, true, true));
		assertThat(CONNECT.requests("/register/status").getLast().body())
				.isEqualTo("{\"senderDomain\":\"mail.example.org\"}");

		// A gateway from before social sign-in knows none of the fields.
		CONNECT.answer("/register/status", 200, "{\"domainVerified\":true}");
		assertThat(socialGateway.refresh()).isEqualTo(SocialGateway.Status.NONE);

		// Refused: nothing is offered.
		connectSays(STATUS_BOTH);
		CONNECT.answer("/register/status", 401, "{\"error\":\"social_unauthorized\"}");
		assertThat(socialGateway.refresh()).isEqualTo(SocialGateway.Status.NONE);
	}

	@Test
	void aShortOutageKeepsWhatConnectLastSaid() {
		CONNECT.answer("/register/status", 503, "{}");
		assertThat(socialGateway.refresh()).isEqualTo(new SocialGateway.Status(true, true, true));

		CONNECT.answer("/register/status", 200, "{}");
		CONNECT.delay(socialGateway.timeout().toMillis() + 1_000);
		assertThat(socialGateway.refresh()).isEqualTo(new SocialGateway.Status(true, true, true));
	}

	@Test
	void withoutAnEnrolmentAnOutageHoldsNothing() {
		ConnectEnrollments.remove(gateway, enrollments);
		assertThat(socialGateway.refresh()).isEqualTo(SocialGateway.Status.NONE);
	}

	@Test
	void refusedCredentialsAndLimitsHaveTheirOwnCodes() {
		CONNECT.answer("/social/redeem", 429, "{\"error\":\"rate_limited\"}");
		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo(SocialGatewayException.RATE_LIMITED));

		CONNECT.answer("/social/redeem", 403, "{\"error\":\"social_forbidden\"}");
		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.onConnectsSide()).isTrue());

		CONNECT.answer("/social/redeem", 401, "{\"error\":\"social_unauthorized\"}");
		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOfSatisfying(SocialGatewayException.class,
				ex -> assertThat(ex.code()).isEqualTo(SocialGatewayException.UNAUTHORIZED));
	}

	@Test
	void aRefusalHasTheStatusAskedAgain() {
		CONNECT.answer("/register/status", 200, "{\"domainVerified\":false}");
		CONNECT.answer("/social/redeem", 403, "{\"error\":\"social_forbidden\"}");

		assertThatThrownBy(() -> socialGateway.redeem("g")).isInstanceOf(SocialGatewayException.class);
		assertThat(socialGateway.status()).isEqualTo(SocialGateway.Status.NONE);
	}
}
