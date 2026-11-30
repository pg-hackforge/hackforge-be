package com.popogonry.hackforge.labsession.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class TargetLocationsTests {

	final TargetLocations targetLocations = new TargetLocations(
			Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC));

	@Test
	void keepsOnlyLastPathPerSession() {
		targetLocations.record(1, "/memos/1");
		targetLocations.record(1, "/memos/2?x=1");
		targetLocations.record(2, "/");

		assertThat(targetLocations.latest(1)).get()
			.isEqualTo(new TargetLocations.TargetLocation("/memos/2?x=1", Instant.parse("2026-11-30T00:00:00Z")));
		targetLocations.forget(1);
		assertThat(targetLocations.latest(1)).isEmpty();
		assertThat(targetLocations.latest(2)).isPresent();
	}

	@Test
	void tooLongPathIsNotRecorded() {
		targetLocations.record(1, "/ok");
		targetLocations.record(1, "/" + "a".repeat(TargetLocations.MAX_PATH));

		assertThat(targetLocations.latest(1)).get().extracting(TargetLocations.TargetLocation::path).isEqualTo("/ok");
	}

}
