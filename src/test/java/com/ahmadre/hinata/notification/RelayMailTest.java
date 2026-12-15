package com.ahmadre.hinata.notification;

import com.ahmadre.hinata.auth.social.SocialGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Apple's private relay delivers only from senders registered with Apple (SPEC 6.6): mail to a
 * relay address leaves only while Connect confirms this server's sender, and is skipped and
 * counted otherwise. Every other address is untouched.
 */
class RelayMailTest {

	private static final String RELAY = "x7k2@privaterelay.appleid.com";

	@SuppressWarnings("unchecked")
	private static MailService mailWhereConnectSays(SocialGateway.Status status) {
		ObjectProvider<SocialGateway> provider = mock(ObjectProvider.class);
		if (status != null) {
			SocialGateway gateway = mock(SocialGateway.class);
			when(gateway.status()).thenReturn(status);
			when(provider.getIfAvailable()).thenReturn(gateway);
		}
		return new MailService(null, null, null, null, null, provider);
	}

	@Test
	void aRelayAddressWaitsForARegisteredSender() {
		MailService mail = mailWhereConnectSays(new SocialGateway.Status(true, true, false));

		assertThat(mail.heldAtAppleRelay(RELAY)).isTrue();
		assertThat(mail.heldAtAppleRelay("X7K2@PrivateRelay.AppleID.com")).isTrue();
		assertThat(mail.relaySkipped()).isEqualTo(2);
	}

	@Test
	void aRegisteredSenderReachesTheRelay() {
		MailService mail = mailWhereConnectSays(new SocialGateway.Status(true, false, true));

		assertThat(mail.heldAtAppleRelay(RELAY)).isFalse();
		assertThat(mail.relaySkipped()).isZero();
	}

	@Test
	void withoutConnectNothingGoesToTheRelay() {
		assertThat(mailWhereConnectSays(null).heldAtAppleRelay(RELAY)).isTrue();
		assertThat(new MailService(null, null, null, null, null, null).heldAtAppleRelay(RELAY)).isTrue();
	}

	@Test
	void otherAddressesAreNotTouched() {
		MailService mail = mailWhereConnectSays(SocialGateway.Status.NONE);

		assertThat(mail.heldAtAppleRelay("ada@example.org")).isFalse();
		assertThat(mail.heldAtAppleRelay("ada@privaterelay.appleid.com.example.org")).isFalse();
		assertThat(mail.relaySkipped()).isZero();
	}

	@Test
	void aReplyToARelayAddressIsNotSent() {
		// No SMTP sender is set up at all: reaching it would fail differently.
		MailService mail = mailWhereConnectSays(SocialGateway.Status.NONE);

		assertThat(mail.sendReply(RELAY, null, "Re: hello", "<p>hi</p>", null, null))
				.isEqualTo(MailService.SendResult.SEND_FAILED);
		assertThat(mail.relaySkipped()).isEqualTo(1);
	}
}
