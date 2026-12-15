package com.ahmadre.hinata.auth.social;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The server's social sign-in key ({@link SocialKey}) and the {@code state} it signs with it for
 * the browser path. A {@code state} is {@code <flowId>.<mac>}: it ties Connect's redirect back to
 * a flow this server started, and nothing else can produce one.
 */
@Service
public class SocialKeys {

	/** What Connect accepts as {@code state}: 1 to 1024 unreserved characters. */
	private static final Pattern STATE = Pattern.compile("[A-Za-z0-9._~-]{1,1024}");
	private static final Pattern FLOW_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
	private static final byte[] STATE_LABEL = "hinata-social-state-v1".getBytes(StandardCharsets.UTF_8);
	private static final SecureRandom RANDOM = new SecureRandom();

	private final SocialKeyRepository repository;
	private volatile String key;

	public SocialKeys(SocialKeyRepository repository) {
		this.repository = repository;
	}

	/** The key, made and stored on first use. Two servers racing keep the one stored first. */
	public String pairwiseKey() {
		String current = key;
		if (current != null) {
			return current;
		}
		synchronized (this) {
			if (key == null) {
				key = repository.findById(SocialKey.SINGLETON_ID).map(SocialKey::getPairwiseKey)
						.orElseGet(this::create);
			}
			return key;
		}
	}

	/** A {@code state} for the flow {@code flowId}, which must be URL-safe and at most 128 characters. */
	public String sign(String flowId) {
		if (flowId == null || !FLOW_ID.matcher(flowId).matches()) {
			throw new IllegalArgumentException("flow id");
		}
		return flowId + "." + mac(flowId);
	}

	/** The flow a {@code state} was signed for, if this server signed it. */
	public Optional<String> verify(String state) {
		if (state == null || !STATE.matcher(state).matches()) {
			return Optional.empty();
		}
		int dot = state.lastIndexOf('.');
		if (dot <= 0) {
			return Optional.empty();
		}
		String flowId = state.substring(0, dot);
		if (!FLOW_ID.matcher(flowId).matches()) {
			return Optional.empty();
		}
		byte[] expected = mac(flowId).getBytes(StandardCharsets.US_ASCII);
		byte[] given = state.substring(dot + 1).getBytes(StandardCharsets.US_ASCII);
		return MessageDigest.isEqual(expected, given) ? Optional.of(flowId) : Optional.empty();
	}

	private String create() {
		byte[] bytes = new byte[32];
		RANDOM.nextBytes(bytes);
		String fresh = Base64.getEncoder().encodeToString(bytes);
		try {
			repository.insert(new SocialKey(fresh, System.currentTimeMillis()));
			return fresh;
		} catch (DuplicateKeyException raced) {
			return repository.findById(SocialKey.SINGLETON_ID).map(SocialKey::getPairwiseKey)
					.orElseThrow(() -> raced);
		}
	}

	/** HMAC over the flow id with a key of its own, derived from the pairwise key. */
	private String mac(String flowId) {
		try {
			Mac derive = Mac.getInstance("HmacSHA256");
			derive.init(new SecretKeySpec(Base64.getDecoder().decode(pairwiseKey()), "HmacSHA256"));
			byte[] stateKey = derive.doFinal(STATE_LABEL);
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(stateKey, "HmacSHA256"));
			byte[] out = mac.doFinal(flowId.getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
		} catch (GeneralSecurityException ex) {
			throw new IllegalStateException("HMAC unavailable", ex);
		}
	}
}
