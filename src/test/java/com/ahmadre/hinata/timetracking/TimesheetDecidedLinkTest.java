package com.ahmadre.hinata.timetracking;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

/** A decided timesheet opens on its own period, not on whatever period is current. */
class TimesheetDecidedLinkTest {

	@Test
	void decidedLink_namesThePeriodAndTheProject() {
		TimesheetApproval approval = TimesheetApproval.builder()
				.periodStart(LocalDate.of(2026, 8, 1)).projectId("p-1").build();

		assertThat(TimesheetApprovalService.decidedLink(approval))
				.isEqualTo("/time/timesheet?date=2026-08-01&project=p-1");
	}

	@Test
	void decidedLink_withoutAPeriod_opensTheTimesheet() {
		assertThat(TimesheetApprovalService.decidedLink(TimesheetApproval.builder().build()))
				.isEqualTo("/time/timesheet");
	}
}
