package com.ahmadre.hinata.common;

import com.ahmadre.openfle.core.FieldEncryptionException;
import com.ahmadre.openfle.core.QueryableFieldNotReadyException;
import com.ahmadre.openfle.core.key.KeyChangeInProgressException;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.HandlerMapping;

import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Maps exceptions to a stable JSON error shape without ever leaking
 * stack traces or internals to the client (OWASP A05/A09). Messages are
 * localized against {@code messages*.properties} using the request locale
 * (Accept-Language).
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

	private final MessageSource messages;

	public GlobalExceptionHandler(MessageSource messages) {
		this.messages = messages;
	}

	/**
	 * {@code details} carries machine-readable facts for the handful of refusals a
	 * client has to act on rather than print — see {@link ApiException#getDetails()}.
	 * Omitted when empty, which is every other error: a client that has never
	 * heard of the field sees exactly the shape it saw before.
	 */
	public record ApiError(int status, String error, String message, Instant timestamp,
			Map<String, String> fieldErrors,
			@JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> details) {

		static ApiError of(HttpStatus status, String message, Map<String, String> fieldErrors) {
			return of(status, message, fieldErrors, Map.of());
		}

		static ApiError of(HttpStatus status, String message, Map<String, String> fieldErrors,
				Map<String, String> details) {
			return new ApiError(status.value(), status.getReasonPhrase(), message, Instant.now(),
					fieldErrors, details);
		}
	}

	/** Resolves an i18n key for the current request locale, falling back to the key itself. */
	private String t(String key, Object... args) {
		Locale locale = LocaleContextHolder.getLocale();
		return messages.getMessage(key, args, key, locale);
	}

	/**
	 * Streaming endpoints (e.g. the SSE attachment / issue-link streams) are mapped
	 * with {@code produces = text/event-stream}, which presets the response
	 * Content-Type. If the handler throws <em>before</em> the stream opens, that
	 * preset would force the JSON {@link ApiError} through a non-existent
	 * text/event-stream converter (HttpMessageNotWritableException → masked 500),
	 * and the client's {@code Accept: text/event-stream} would otherwise yield a
	 * 406. Resetting the preset/attribute to JSON lets the real error status and
	 * body reach the client unchanged.
	 *
	 * <p>Once the stream <em>has</em> opened (the initial frame is flushed → the
	 * response is committed), nothing more can be written: the Content-Type is
	 * locked and any error body throws on serialization. This is the normal path
	 * when an SSE client simply disconnects. {@code false} is returned so callers
	 * skip writing a body entirely.
	 *
	 * @return {@code true} if an error body can still be written; {@code false}
	 *         when the response is already committed.
	 */
	private boolean allowJsonError(HttpServletRequest request, HttpServletResponse response) {
		if (response != null && response.isCommitted()) {
			return false;
		}
		if (request != null) {
			request.removeAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);
		}
		if (response != null && MediaType.TEXT_EVENT_STREAM_VALUE.equals(response.getContentType())) {
			response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		}
		return true;
	}

	@ExceptionHandler(ApiException.class)
	public ResponseEntity<ApiError> handleApi(ApiException ex, HttpServletRequest request,
			HttpServletResponse response) {
		if (!allowJsonError(request, response)) return null;
		String message = t(ex.getMessageKey(), ex.getArgs());
		return ResponseEntity.status(ex.getStatus())
				.body(ApiError.of(ex.getStatus(), message, null, ex.getDetails()));
	}

	/**
	 * A searchable encrypted field is not writable while the data key of its scope
	 * changes, and not searchable until every stored value is confirmed in the
	 * searchable form after an upgrade. Both end on their own within minutes, so the
	 * client is told to come back instead of seeing a server error. The log names
	 * the field, never a value.
	 */
	@ExceptionHandler({KeyChangeInProgressException.class, QueryableFieldNotReadyException.class})
	public ResponseEntity<ApiError> handleTryAgainShortly(FieldEncryptionException ex, HttpServletRequest request,
			HttpServletResponse response) {
		if (!allowJsonError(request, response)) return null;
		log.warn("Request refused for now: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
				.header(HttpHeaders.RETRY_AFTER, "60")
				.body(ApiError.of(HttpStatus.SERVICE_UNAVAILABLE, t("error.tryAgainShortly"), null));
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException ex) {
		Map<String, String> fields = new HashMap<>();
		ex.getBindingResult().getFieldErrors()
				.forEach(fe -> fields.put(fe.getField(), fe.getDefaultMessage()));
		return ResponseEntity.badRequest()
				.body(ApiError.of(HttpStatus.BAD_REQUEST, t("error.validationFailed"), fields));
	}

	/**
	 * Malformed JSON, a wrong field type (e.g. an object where a string is
	 * expected) or an unreadable body is a client error — return 400, not 500
	 * (OWASP A04/A09). No parser detail is echoed back.
	 */
	@ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
	public ResponseEntity<ApiError> handleUnreadable(
			org.springframework.http.converter.HttpMessageNotReadableException ex) {
		return ResponseEntity.badRequest()
				.body(ApiError.of(HttpStatus.BAD_REQUEST, t("error.malformedBody"), null));
	}

	/**
	 * A query or path parameter that is missing, or that will not convert.
	 *
	 * <p>Spring has its own 400 for both of these, in
	 * {@code DefaultHandlerExceptionResolver} — but an {@code @ExceptionHandler}
	 * runs first, and the {@code Exception} catch-all below matches everything.
	 * So without this method {@code ?page=abc}, {@code ?from=notadate} and a
	 * missing required parameter all answered 500 with a stack trace on disk:
	 * one cheap GET each, repeatable by anyone signed in, and enough of them to
	 * make the error log useless for spotting a real incident.
	 *
	 * <p>Logged at debug, not error. It is a client's mistake, and there is
	 * nothing here for an operator to act on.
	 *
	 * <p>Narrow on purpose. The obvious spelling is the base
	 * {@code TypeMismatchException}, and it is wrong: {@code
	 * ConversionNotSupportedException} extends it and means the opposite — no
	 * converter is registered, which is a server fault Spring's own resolver maps
	 * to 500 deliberately. Catching the subtree would answer a misconfiguration
	 * with "your parameter is bad", at debug level, where nobody would ever see
	 * it.
	 */
	@ExceptionHandler({
			org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
			org.springframework.web.bind.MissingServletRequestParameterException.class })
	public ResponseEntity<ApiError> handleBadParameter(Exception ex) {
		log.debug("Bad request parameter", ex);
		String name = switch (ex) {
			case org.springframework.web.bind.MissingServletRequestParameterException missing ->
				missing.getParameterName();
			case org.springframework.web.method.annotation.MethodArgumentTypeMismatchException mismatch ->
				mismatch.getName();
			default -> null;
		};
		// The parameter's name, never the value: the value is the caller's, and
		// echoing it back is how a reflected payload reaches a log viewer.
		return ResponseEntity.badRequest()
				.body(ApiError.of(HttpStatus.BAD_REQUEST, t("error.validationFailed"),
						name == null ? null : Map.of(name, t("error.badParameter"))));
	}

	@ExceptionHandler(MaxUploadSizeExceededException.class)
	public ResponseEntity<ApiError> handleUploadSize(MaxUploadSizeExceededException ex) {
		return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
				.body(ApiError.of(HttpStatus.PAYLOAD_TOO_LARGE, t("error.uploadTooLarge"), null));
	}

	@ExceptionHandler(AuthenticationException.class)
	public ResponseEntity<ApiError> handleAuth(AuthenticationException ex, HttpServletRequest request,
			HttpServletResponse response) {
		if (!allowJsonError(request, response)) return null;
		return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
				.body(ApiError.of(HttpStatus.UNAUTHORIZED, t("error.auth.required"), null));
	}

	@ExceptionHandler(AccessDeniedException.class)
	public ResponseEntity<ApiError> handleDenied(AccessDeniedException ex, HttpServletRequest request,
			HttpServletResponse response) {
		if (!allowJsonError(request, response)) return null;
		return ResponseEntity.status(HttpStatus.FORBIDDEN)
				.body(ApiError.of(HttpStatus.FORBIDDEN, t("error.accessDenied"), null));
	}

	/**
	 * A URL nothing is mapped to. Spring raises this from the static-resource
	 * handler that picks up whatever no controller claimed, and with no handler
	 * for it the catch-all below answered every unknown path with a 500 and a
	 * stack trace at ERROR level — so a client could not tell "wrong URL" from
	 * "the server broke", and anything walking the API wrote a stack trace per
	 * probe into the log. It is a 404, and an unremarkable one.
	 */
	@ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
	public ResponseEntity<ApiError> handleNoRoute(
			org.springframework.web.servlet.resource.NoResourceFoundException ex,
			HttpServletRequest request, HttpServletResponse response) {
		if (!allowJsonError(request, response)) return null;
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(ApiError.of(HttpStatus.NOT_FOUND, t("error.routeNotFound"), null));
	}

	/**
	 * A mapped URL asked with a method it does not take — a PUT where the API
	 * takes a PATCH. Like the unknown path above, the catch-all turned it into a
	 * 500 with a stack trace, telling a client its request broke the server when
	 * it was only the wrong verb. It is a 405, with the allowed methods named.
	 */
	@ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
	public ResponseEntity<ApiError> handleWrongMethod(
			org.springframework.web.HttpRequestMethodNotSupportedException ex,
			HttpServletRequest request, HttpServletResponse response) {
		if (!allowJsonError(request, response)) return null;
		ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED);
		if (ex.getSupportedHttpMethods() != null && !ex.getSupportedHttpMethods().isEmpty()) {
			builder.allow(ex.getSupportedHttpMethods().toArray(org.springframework.http.HttpMethod[]::new));
		}
		return builder.body(ApiError.of(HttpStatus.METHOD_NOT_ALLOWED, t("error.methodNotAllowed"), null));
	}

	@ExceptionHandler(Exception.class)
	public ResponseEntity<ApiError> handleUnexpected(Exception ex, HttpServletRequest request,
			HttpServletResponse response) {
		// Response already committed → an open SSE stream the client dropped. There
		// is nothing left to send; log quietly and write no body (avoids the
		// HttpMessageNotWritableException the JSON converter would throw here).
		if (!allowJsonError(request, response)) {
			log.debug("Exception after the response was committed (likely an SSE disconnect): {}",
					ex.toString());
			return null;
		}
		log.error("Unhandled exception", ex);
		return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
				.body(ApiError.of(HttpStatus.INTERNAL_SERVER_ERROR, t("error.internal"), null));
	}
}
