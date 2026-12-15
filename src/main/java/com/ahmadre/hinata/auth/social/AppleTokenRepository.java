package com.ahmadre.hinata.auth.social;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

interface AppleTokenRepository extends MongoRepository<AppleToken, String> {

	Optional<AppleToken> findByUserIdAndClientId(String userId, String clientId);

	List<AppleToken> findByUserId(String userId);

	void deleteByUserId(String userId);
}
