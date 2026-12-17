package com.ahmadre.hinata.timeoff;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** A notification about a request opens that request, over the list of whoever reads it. */
class TimeOffLinksTest {

	@Test
	void requestLink_opensTheRequestOverTheOwnRequests() {
		TimeOffRequest request = TimeOffRequest.builder().id("r-1").build();

		assertThat(TimeOffRequestService.requestLink(request))
				.isEqualTo("/time/absences?scope=requests&request=r-1");
	}

	@Test
	void inboxLink_opensTheRequestOverTheInbox() {
		TimeOffRequest request = TimeOffRequest.builder().id("r-1").build();

		assertThat(TimeOffRequestService.inboxLink(request))
				.isEqualTo("/time/absences?scope=inbox&request=r-1");
	}
}
