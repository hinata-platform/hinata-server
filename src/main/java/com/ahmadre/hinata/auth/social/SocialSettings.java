package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsGuard;
import com.ahmadre.hinata.setup.SettingsPrefill;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The social sign-in switches as a settings save sees them (SPEC 6.5, 14.4).
 *
 * <ul>
 *   <li>A save without them keeps what is stored: a client that does not know them changes nothing.</li>
 *   <li>Google on with Apple off turns Apple on too, and the answer says so. Apple off while Google
 *       stays on is refused: whoever wants Apple off turns Google off first.</li>
 *   <li>A switch goes on only while Connect offers that provider to this server, enrolled and with
 *       its domain verified. One that is on already stays savable when Connect goes away; then
 *       nothing is offered until it returns.</li>
 * </ul>
 */
@Component
public class SocialSettings implements SettingsGuard, SettingsPrefill {

	private final SocialGateway gateway;
	private final SocialAvailability availability;

	public SocialSettings(SocialGateway gateway, SocialAvailability availability) {
		this.gateway = gateway;
		this.availability = availability;
	}

	/**
	 * Brings [after] into shape before anything checks or stores it, and says whether Apple was
	 * switched on for Google.
	 */
	public boolean normalize(ServerSettings before, ServerSettings after) {
		ServerSettings.App was = before.getApp();
		ServerSettings.App app = after.getApp();
		if (app.getSocialAppleEnabled() == null) {
			app.setSocialAppleEnabled(was.getSocialAppleEnabled());
		}
		if (app.getSocialGoogleEnabled() == null) {
			app.setSocialGoogleEnabled(was.getSocialGoogleEnabled());
		}
		app.setSocialAllowedDomains(app.getSocialAllowedDomains() == null ? was.getSocialAllowedDomains()
				: domains(app.getSocialAllowedDomains()));
		boolean google = Boolean.TRUE.equals(app.getSocialGoogleEnabled());
		if (!google || Boolean.TRUE.equals(app.getSocialAppleEnabled())) {
			return false;
		}
		if (Boolean.TRUE.equals(was.getSocialGoogleEnabled()) && Boolean.TRUE.equals(was.getSocialAppleEnabled())) {
			throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.appleRequiredForGoogle");
		}
		app.setSocialAppleEnabled(true);
		return true;
	}

	@Override
	public void check(ServerSettings before, ServerSettings after) {
		List<String> switchedOn = new ArrayList<>();
		if (on(after.getApp().getSocialAppleEnabled()) && !on(before.getApp().getSocialAppleEnabled())) {
			switchedOn.add(SocialAvailability.APPLE);
		}
		if (on(after.getApp().getSocialGoogleEnabled()) && !on(before.getApp().getSocialGoogleEnabled())) {
			switchedOn.add(SocialAvailability.GOOGLE);
		}
		if (switchedOn.isEmpty()) {
			return;
		}
		// Asked now, not from the cache: the admin may have just verified the domain.
		gateway.refresh();
		List<String> connect = availability.connectOffers();
		for (String provider : switchedOn) {
			if (!connect.contains(provider)) {
				throw ApiException.refusal(HttpStatus.CONFLICT, "error.social.connectRequired",
						Map.of("provider", provider));
			}
		}
	}

	@Override
	public void prefill(ServerSettings settings) {
		settings.getApp().setSocialConnectProviders(availability.connectOffers());
	}

	/** Lower case, without a leading {@code @}, blanks and repeats dropped, in the order given. */
	static List<String> domains(List<String> given) {
		Set<String> plain = new LinkedHashSet<>();
		for (String domain : given) {
			if (domain == null) {
				continue;
			}
			String cleaned = domain.strip().toLowerCase(Locale.ROOT).replaceFirst("^@", "");
			if (!cleaned.isEmpty()) {
				plain.add(cleaned);
			}
		}
		return List.copyOf(plain);
	}

	private static boolean on(Boolean value) {
		return Boolean.TRUE.equals(value);
	}
}
