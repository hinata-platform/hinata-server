package com.ahmadre.hinata.common;

import com.ahmadre.openfle.core.QueryableFieldNotReadyException;
import com.ahmadre.openfle.core.key.KeyChangeInProgressException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A searchable field is briefly not writable while its data key changes, and not
 * searchable until its values are confirmed after an upgrade. Both pass on their
 * own, so the client hears 503 with a time to come back, not the server's 500.
 */
class GlobalExceptionHandlerTryAgainTest {

	private GlobalExceptionHandler handler() {
		StaticMessageSource messages = new StaticMessageSource();
		messages.addMessage("error.tryAgainShortly", Locale.ENGLISH, "Please try again in a minute.");
		LocaleContextHolder.setLocale(Locale.ENGLISH);
		return new GlobalExceptionHandler(messages);
	}

	@AfterEach
	void resetLocale() {
		LocaleContextHolder.resetLocaleContext();
	}

	@Test
	void aWriteDuringAKeyChangeIsAFiveOhThreeWithRetryAfter() {
		ResponseEntity<GlobalExceptionHandler.ApiError> answer = handler().handleTryAgainShortly(
				new KeyChangeInProgressException("deviceToken.token", "default"),
				new MockHttpServletRequest("POST", "/api/v1/me/devices"), new MockHttpServletResponse());

		assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("60");
		assertThat(answer.getBody().message()).isEqualTo("Please try again in a minute.");
	}

	@Test
	void aSearchBeforeTheFieldIsConfirmedIsAFiveOhThreeWithRetryAfter() {
		ResponseEntity<GlobalExceptionHandler.ApiError> answer = handler().handleTryAgainShortly(
				new QueryableFieldNotReadyException("deviceToken.token"),
				new MockHttpServletRequest("POST", "/api/v1/me/devices"), new MockHttpServletResponse());

		assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("60");
		assertThat(answer.getBody().message()).isEqualTo("Please try again in a minute.");
	}
}
