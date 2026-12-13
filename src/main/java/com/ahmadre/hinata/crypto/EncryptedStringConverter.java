package com.ahmadre.hinata.crypto;

import org.springframework.data.convert.PropertyValueConverter;
import org.springframework.data.convert.ValueConversionContext;
import org.springframework.data.mongodb.core.mapping.MongoPersistentProperty;

/**
 * Encrypts one {@link EncryptedFields.Field} on its way into MongoDB and decrypts it on
 * the way out.
 *
 * <p>With a key, every text value is written encrypted. Without one it is written as it
 * is. A stored value in the encrypted form is always decrypted, and fails without a key;
 * any other stored value is a plaintext value from before and is read as it is, until
 * {@link DataSecretMigration} carries it over.
 */
public class EncryptedStringConverter
		implements PropertyValueConverter<Object, Object, ValueConversionContext<MongoPersistentProperty>> {

	private final DataCipher cipher;
	private final String field;

	public EncryptedStringConverter(DataCipher cipher, String field) {
		this.cipher = cipher;
		this.field = field;
	}

	@Override
	public Object read(Object value, ValueConversionContext<MongoPersistentProperty> context) {
		return value instanceof String stored && DataCipher.isEncrypted(stored) ? cipher.decrypt(stored, field) : value;
	}

	@Override
	public Object write(Object value, ValueConversionContext<MongoPersistentProperty> context) {
		return value instanceof String plain && cipher.isConfigured() ? cipher.encrypt(plain, field) : value;
	}
}
