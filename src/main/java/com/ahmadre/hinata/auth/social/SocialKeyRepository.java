package com.ahmadre.hinata.auth.social;

import org.springframework.data.mongodb.repository.MongoRepository;

/** The one {@link SocialKey} document. */
public interface SocialKeyRepository extends MongoRepository<SocialKey, String> {
}
