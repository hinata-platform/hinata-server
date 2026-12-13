package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.git.GitSecretMissingException;
import com.ahmadre.hinata.git.TokenCipher;
import com.ahmadre.openfle.core.FieldContext;
import com.ahmadre.openfle.core.FieldEncryptionException;
import com.ahmadre.openfle.core.LegacyValueReader;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads the values hinata stored before OpenFLE, so OpenFLE's migration can carry them
 * over: {@code v1:} values of {@link DataCipher} in the fields of {@link EncryptedFields},
 * and both formats of {@link TokenCipher} in the Git fields.
 *
 * <p>Which format applies is decided by the field, never by the value alone: a
 * {@code v1:} value copied from a data field into a Git field (or back) does not open,
 * because each format authenticates what the value is for. A value that does not open
 * stays as it is, and the migration counts it as failed. The message names the field
 * and nothing of the value.
 */
@Component
public class HinataLegacyValues implements LegacyValueReader {

	/** Git fields and the purpose their old values were bound to. */
	static final Map<String, String> GIT_PURPOSES = Map.of(
			"git.token", TokenCipher.TOKEN,
			"git.webhookSecret", TokenCipher.WEBHOOK,
			"git.oauthSessionToken", TokenCipher.OAUTH_SESSION);

	private static final Set<String> DATA_FIELDS = EncryptedFields.ALL.stream()
			.map(EncryptedFields.Field::id)
			.collect(Collectors.toUnmodifiableSet());

	private final DataCipher dataCipher;
	private final TokenCipher tokenCipher;

	public HinataLegacyValues(DataCipher dataCipher, TokenCipher tokenCipher) {
		this.dataCipher = dataCipher;
		this.tokenCipher = tokenCipher;
	}

	@Override
	public boolean supports(Object stored, FieldContext context) {
		if (!(stored instanceof String text) || text.isBlank()) {
			return false;
		}
		if (DATA_FIELDS.contains(context.name())) {
			// Any other string in a data field is plaintext from before HINATA_DATA_SECRET.
			return DataCipher.isEncrypted(text);
		}
		// Git fields never held plaintext: every string is one of TokenCipher's formats.
		return GIT_PURPOSES.containsKey(context.name());
	}

	@Override
	public Object read(Object stored, FieldContext context) {
		String text = (String) stored;
		String field = context.name();
		try {
			String plain = DATA_FIELDS.contains(field)
					? dataCipher.decrypt(text, field)
					: tokenCipher.decrypt(text, GIT_PURPOSES.get(field));
			if (plain == null) {
				throw unreadable(field);
			}
			return plain;
		}
		catch (IllegalArgumentException | IllegalStateException | GitSecretMissingException _) {
			throw unreadable(field);
		}
	}

	/** A fresh exception without a cause, so nothing of the stored value travels with it. */
	private static FieldEncryptionException unreadable(String field) {
		return new FieldEncryptionException("The earlier value of " + field + " cannot be read with the configured secrets");
	}
}
