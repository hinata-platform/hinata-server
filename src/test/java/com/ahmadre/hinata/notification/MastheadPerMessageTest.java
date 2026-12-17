package com.ahmadre.hinata.notification;

import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Every mail carries its band under a Content-ID of its own. Mail apps keep inline images by
 * Content-ID: with one fixed ID, the band of one Hinata server showed up in a mail from another
 * server that reached the same mailbox.
 */
class MastheadPerMessageTest {

	private final List<MimeMessage> sent = new ArrayList<>();

	@SuppressWarnings("unchecked")
	private MailService mail() {
		JavaMailSender sender = mock(JavaMailSender.class);
		when(sender.createMimeMessage()).thenAnswer(call -> new MimeMessage(Session.getInstance(new Properties())));
		doAnswer(call -> sent.add(call.getArgument(0))).when(sender).send(any(MimeMessage.class));
		SmtpMailSenderProvider smtp = mock(SmtpMailSenderProvider.class);
		when(smtp.sender()).thenReturn(sender);
		when(smtp.fromAddress()).thenReturn("hinata@example.org");
		ObjectProvider<SpringTemplateEngine> engine = mock(ObjectProvider.class);
		when(engine.getIfAvailable()).thenReturn(EmailFixtures.engine());
		return new MailService(null, engine, smtp, EmailFixtures.settings(), EmailFixtures.brandLogo(), null);
	}

	private static Map<String, Object> model() {
		Map<String, Object> model = new HashMap<>();
		model.put("locale", "en");
		model.put("displayName", "Ada");
		return model;
	}

	/** The Content-ID of the band attached to [message], and the source the body names. */
	private static String[] bandOf(MimeMessage message) throws Exception {
		// The parts take their final headers when the message is saved, as on the wire.
		message.saveChanges();
		String cid = null;
		String html = null;
		List<Part> parts = new ArrayList<>(List.of(message));
		while (!parts.isEmpty()) {
			Part part = parts.removeFirst();
			if (part.getContent() instanceof Multipart multipart) {
				for (int i = 0; i < multipart.getCount(); i++) {
					BodyPart child = multipart.getBodyPart(i);
					parts.add(child);
				}
			} else if (part.isMimeType("text/html")) {
				html = (String) part.getContent();
			} else if (part.getHeader("Content-ID") != null) {
				cid = part.getHeader("Content-ID")[0].replaceAll("[<>]", "");
			}
		}
		return new String[] {cid, html};
	}

	@Test
	void eachMailNamesItsOwnBand() throws Exception {
		MailService mail = mail();

		assertThat(mail.sendTemplateSync("ada@example.org", "Deleted", "email/account-deleted", model())).isTrue();
		assertThat(mail.sendTemplateSync("ada@example.org", "Deleted", "email/account-deleted", model())).isTrue();

		String[] first = bandOf(sent.get(0));
		String[] second = bandOf(sent.get(1));
		assertThat(first[0]).startsWith(MailService.MASTHEAD_CID + "-");
		assertThat(second[0]).startsWith(MailService.MASTHEAD_CID + "-").isNotEqualTo(first[0]);
		// The body points at the band that travels with it, not at a shared name.
		assertThat(first[1]).contains("cid:" + first[0]).doesNotContain("cid:" + MailService.MASTHEAD_CID + "\"");
		assertThat(second[1]).contains("cid:" + second[0]);
	}
}
