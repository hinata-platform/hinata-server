package com.ahmadre.hinata.auth.social;

import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Which social sign-ins this server offers: those switched on that Connect offers too, Google
 * only together with Apple (App Review 4.8). Meta and the start of every sign-in ask here.
 */
@Component
public class SocialAvailability {

	public static final String APPLE = "apple";
	public static final String GOOGLE = "google";

	private final SettingsService settings;
	private final SocialGateway gateway;

	public SocialAvailability(SettingsService settings, SocialGateway gateway) {
		this.settings = settings;
		this.gateway = gateway;
	}

	/** {@code []}, {@code ["apple"]} or {@code ["apple", "google"]}. */
	public List<String> offered() {
		return offered(settings.current().getApp());
	}

	/** As {@link #offered()}, for the switches in [app]. */
	public List<String> offered(ServerSettings.App app) {
		List<String> connect = connectOffers();
		if (!Boolean.TRUE.equals(app.getSocialAppleEnabled()) || !connect.contains(APPLE)) {
			return List.of();
		}
		if (Boolean.TRUE.equals(app.getSocialGoogleEnabled()) && connect.contains(GOOGLE)) {
			return List.of(APPLE, GOOGLE);
		}
		return List.of(APPLE);
	}

	/** Whether [provider] is offered right now. */
	public boolean isOffered(String provider) {
		return offered().contains(provider);
	}

	/** What Connect offers this server, whatever the switches say; Google only with Apple. */
	public List<String> connectOffers() {
		SocialGateway.Status status = gateway.status();
		if (!status.apple()) {
			return List.of();
		}
		return status.google() ? List.of(APPLE, GOOGLE) : List.of(APPLE);
	}
}
