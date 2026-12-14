package com.ahmadre.hinata.notification;

import com.ahmadre.openfle.core.FieldContext;
import com.ahmadre.openfle.core.LegacyValueReader;
import org.springframework.stereotype.Component;

/**
 * Reads the push tokens that earlier versions stored in plaintext, so that OpenFLE's migration encrypts them at the
 * first start. It takes a string in {@code deviceToken.token} and nothing else: every other encrypted field keeps
 * refusing plaintext. Goes once every installation reports no token left to convert.
 */
@Component
public class PlaintextDeviceTokens implements LegacyValueReader {

	static final String FIELD = "deviceToken.token";

	@Override
	public boolean supports(Object stored, FieldContext context) {
		return FIELD.equals(context.name()) && stored instanceof String token && !token.isBlank();
	}

	@Override
	public Object read(Object stored, FieldContext context) {
		return stored;
	}
}
