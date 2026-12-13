package com.ahmadre.hinata.config;

import static org.assertj.core.api.Assertions.assertThat;

import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.Test;

/**
 * Outgoing TLS (mail, Git providers, push, the gateway) must offer the hybrid
 * post-quantum key exchange first. JDK 25.0.5 and newer do so by default; this
 * test fails if an older base image or an overridden jdk.tls.namedGroups
 * slips into the build.
 */
class TlsKeyExchangePolicyTest {

	@Test
	void jvmOffersHybridPostQuantumGroupFirst() throws Exception {
		String[] groups = SSLContext.getDefault().getDefaultSSLParameters().getNamedGroups();
		assertThat(groups).as("JDK >= 25.0.5 nötig; jdk.tls.namedGroups darf nicht überschrieben sein").isNotEmpty();
		assertThat(groups[0]).isEqualTo("X25519MLKEM768");
	}

}
