package com.ahmadre.hinata.crypto;

import org.springframework.boot.context.properties.PropertyMapper;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;

/**
 * Registers {@link EncryptedStringConverter} for every {@link EncryptedFields.Field}.
 *
 * <p>This replaces Spring Boot's own {@code mongoCustomConversions} bean, so it carries
 * over the one setting that bean applies ({@code spring.data.mongodb.representation.big-decimal}).
 * Converters declared with {@code @ValueConverter} on a field keep working beside these.
 */
@Configuration(proxyBeanMethods = false)
public class DataEncryptionConfig {

	@Bean
	MongoCustomConversions mongoCustomConversions(DataMongoProperties properties, DataCipher cipher) {
		return MongoCustomConversions.create(configurer -> {
			PropertyMapper.get().from(properties.getRepresentation()::getBigDecimal).to(configurer::bigDecimal);
			configurer.configurePropertyConversions(registrar -> EncryptedFields.ALL.forEach(field ->
					registrar.registerConverter(field.owner(), field.property(),
							new EncryptedStringConverter(cipher, field.id()))));
		});
	}
}
