package com.ahmadre.hinata.meta;

import com.ahmadre.hinata.auth.social.SocialAvailability;
import com.ahmadre.hinata.common.FeatureFlags;
import com.ahmadre.hinata.config.HinataProperties;
import com.ahmadre.hinata.setup.BrandLogoService;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.HouseRules;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Tag(name = "Public", description = "Unauthenticated server metadata")
@RestController
@RequiredArgsConstructor
@Slf4j
public class MetaController {

	private final HinataProperties properties;
	private final SettingsService settings;
	private final com.ahmadre.hinata.auth.AuthPolicy authPolicy;
	private final com.ahmadre.hinata.auth.SecurityPolicy securityPolicy;
	private final FeatureFlags featureFlags;
	private final com.ahmadre.hinata.project.ProjectTemplatePolicy templatePolicy;
	private final BrandLogoService brandLogo;
	private final com.ahmadre.hinata.setup.OperatorContact operatorContact;
	private final ObjectProvider<HouseRules> houseRules;
	private final com.ahmadre.hinata.storage.UploadGate uploadGate;
	private final SocialAvailability socialAvailability;

	/**
	 * What the server's moderation can do, for the app to offer reporting and blocking (HIN-26):
	 * 1 since both arrived. Both are always there, on every instance, with no switch, so this is
	 * a constant and no flag.
	 */
	static final int MODERATION_VERSION = 1;

	@Value("${hinata.version:1.0.0}")
	private String serverVersion;

	public record Meta(String serverVersion, String minAppVersion, String organizationName,
			String logoUrl, boolean setupCompleted, String privacyPolicyUrl,
			String iosStoreUrl, String androidStoreUrl, String macosStoreUrl,
			String windowsStoreUrl, String linuxStoreUrl,
			Map<String, Boolean> featureFlags, boolean localAuthEnabled,
			boolean registrationEnabled, boolean adminApprovalRequired, UploadLimits uploadLimits,
			int passwordMinLength,
			/**
			 * How a new relative deadline counts where a project does not say:
			 * {@code CALENDAR} or {@code WORKING}, the organisation's default.
			 */
			String defaultDeadlineBasis,
			/**
			 * Whether shift planning could be switched on here at all. False on an
			 * instance without Mongo transactions (no replica set), where the admin
			 * area shows the reason instead of the switch. Not part of
			 * {@code featureFlags}: it is a property of the deployment, not a flag.
			 */
			boolean shiftPlanningAvailable,
			/** Moderation's version and the operator's published contact (HIN-26). */
			ModerationMeta moderation,
			/** Sign-in with Apple and Google, as far as this server offers it (HP-24). */
			SocialSignIn socialSignIn) {
	}

	/**
	 * The social sign-ins offered here: {@code []}, {@code ["apple"]} or {@code ["apple", "google"]},
	 * never Google alone. Not in {@code /auth/sso/providers}: the published app would show those as
	 * generic buttons.
	 */
	public record SocialSignIn(boolean enabled, List<String> providers) {
	}

	/**
	 * What the app needs before anybody signs in: whether reporting and blocking exist
	 * ({@code version} 1 and up), and whom the operator names for reports and questions. A
	 * missing contact is said as such rather than filled in. Since HIN-175 also the current
	 * version of the house rules, their public page and the form for reports without an account;
	 * all three null on a server without them.
	 */
	public record ModerationMeta(int version, String operatorName, String contactEmail, String imprintUrl,
			boolean contactMissing, Integer rulesVersion, String rulesUrl, String reportUrl) {
	}

	/** The flag whose availability {@link Meta#shiftPlanningAvailable()} reports. */
	private static final String SHIFT_PLANNING_FLAG = "shift_planning";

	/** Attachment upload constraints so the client can validate before sending. */
	public record UploadLimits(int maxFileMb, int maxFiles, int maxRequestMb,
			java.util.List<String> allowedContentTypes) {
	}

	@Operation(summary = "Server metadata", description = "Returns server version, minimum required app version, feature flags and branding. Called by the app on every start.")
	@SecurityRequirements
	@GetMapping("/api/v1/meta")
	public Meta meta() {
		ServerSettings current = settings.current();
		ServerSettings.App app = current.getApp();
		HinataProperties.App appDefaults = properties.getApp();
		HinataProperties.Storage storage = properties.getStorage();
		// Env defaults, admin override per key, module flags on top — the merge
		// itself lives in FeatureFlags, because the gates that refuse a request
		// have to answer exactly what this told the app.
		Map<String, Boolean> flags = featureFlags.effective();
		return new Meta(
				serverVersion,
				firstNonBlank(app.getMinVersion(), appDefaults.getMinVersion()),
				current.getOrganizationName(),
				current.getGeneral().getLogoUrl(),
				current.isSetupCompleted(),
				firstNonBlank(app.getPrivacyPolicyUrl(), appDefaults.getPrivacyPolicyUrl()),
				firstNonBlank(app.getIosStoreUrl(), appDefaults.getIosStoreUrl()),
				firstNonBlank(app.getAndroidStoreUrl(), appDefaults.getAndroidStoreUrl()),
				firstNonBlank(app.getMacosStoreUrl(), appDefaults.getMacosStoreUrl()),
				firstNonBlank(app.getWindowsStoreUrl(), appDefaults.getWindowsStoreUrl()),
				firstNonBlank(app.getLinuxStoreUrl(), appDefaults.getLinuxStoreUrl()),
				flags,
				authPolicy.localAuthEnabled(),
				authPolicy.registrationEnabled(),
				authPolicy.requireAdminApproval(),
				new UploadLimits(storage.getMaxUploadMb(), storage.getMaxFilesPerRequest(),
						storage.getMaxRequestMb(), uploadGate.attachmentTypes()),
				securityPolicy.passwordMinLength(),
				templatePolicy.defaultBasis().name(),
				// By flag name rather than by class: meta is core and knows no module.
				featureFlags.available(SHIFT_PLANNING_FLAG),
				moderationMeta(),
				socialSignIn());
	}

	private SocialSignIn socialSignIn() {
		List<String> offered = socialAvailability.offered();
		return new SocialSignIn(!offered.isEmpty(), offered);
	}

	private ModerationMeta moderationMeta() {
		com.ahmadre.hinata.setup.OperatorContact.Contact contact = operatorContact.current();
		HouseRules rules = houseRules.getIfAvailable();
		Integer rulesVersion = rules == null ? null : rules.currentVersion();
		return new ModerationMeta(MODERATION_VERSION, contact.operatorName(), contact.contactEmail(),
				contact.imprintUrl(), contact.missing(), rulesVersion,
				rulesVersion == null ? null : rules.publicRulesUrl(),
				rulesVersion == null ? null : rules.publicReportUrl());
	}

	@Operation(summary = "Organization logo", description = "Serves the organization logo same-origin so clients (incl. the web app and the PDF export) load it without CORS restrictions. An uploaded logo is streamed from object storage; a configured external URL is fetched server-side through the SSRF-hardened image fetcher and cached.")
	@SecurityRequirements
	@GetMapping("/api/v1/meta/logo")
	public ResponseEntity<byte[]> logo(
			@org.springframework.web.bind.annotation.RequestHeader(
					value = "If-None-Match", required = false) String ifNoneMatch) {
		BrandLogoService.BrandAsset asset = brandLogo.display().orElse(null);
		if (asset == null) {
			return ResponseEntity.notFound().build();
		}
		String etag = etagOf(asset.bytes());
		if (etag.equals(ifNoneMatch)) {
			return ResponseEntity.status(304).eTag(etag).build();
		}
		return ResponseEntity.ok()
				.contentType(parseMediaType(asset.contentType()))
				.eTag(etag)
				// Revalidate rather than expire. The ?v= token lives in the *stored*
				// logoUrl, not in the URL a client requests — clients call the bare
				// /api/v1/meta/logo — so a freshness window here would let a shared
				// cache keep serving a logo the operator has already replaced or
				// taken down, with no way to purge it. The strong ETag above makes
				// revalidation a 304, so the bytes are still only sent once.
				.cacheControl(asset.uploaded()
						? CacheControl.noCache().cachePublic()
						: CacheControl.noCache().cachePrivate())
				// This endpoint returns third-party bytes under our own origin. It is
				// never a document: naming it as an attachment-style disposition and
				// stripping every capability keeps a hostile host from using our
				// domain to host a page (nosniff and the chain-wide CSP already stop
				// script; `form-action` does not inherit from default-src, so an HTML
				// body would otherwise still render a same-origin credential form).
				.header("Content-Disposition", "inline; filename=\"logo\"")
				.header("Content-Security-Policy",
						"default-src 'none'; style-src 'unsafe-inline'; sandbox")
				.header("X-Content-Type-Options", "nosniff")
				.body(asset.bytes());
	}

	/** Strong validator over the bytes, so a client re-check costs a 304. */
	private static String etagOf(byte[] bytes) {
		try {
			byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
			return "\"" + HexFormat.of().formatHex(digest, 0, 16) + "\"";
		}
		catch (java.security.NoSuchAlgorithmException ex) {
			return "\"" + Integer.toHexString(java.util.Arrays.hashCode(bytes)) + "\"";
		}
	}

	private static String firstNonBlank(String preferred, String fallback) {
		return preferred != null && !preferred.isBlank() ? preferred : fallback;
	}

	private static MediaType parseMediaType(String raw) {
		try {
			return MediaType.parseMediaType(raw);
		} catch (Exception ignored) {
			return MediaType.APPLICATION_OCTET_STREAM;
		}
	}
}
