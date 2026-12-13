package dev.dashaun.advisorloop.telemetry;

import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class AdvisorTelemetryTest {

	@Test
	void the_worker_keeps_its_parent_observation_and_records_the_classified_outcome() {
		var registry = ObservationRegistry.create();
		var meters = new SimpleMeterRegistry();
		try {
			registry.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
			var telemetry = new AdvisorTelemetry(registry, meters);
			telemetry.observe("advisor.loop.pass", "mode", "dry_run", () -> {
				Observation parent = registry.getCurrentObservation();
				return CompletableFuture.supplyAsync(telemetry
					.propagate(() -> telemetry.observe("advisor.loop.command", "command", "upgrade_plan_get", () -> {
						assertThat(registry.getCurrentObservation().getContext().getParentObservation())
							.isSameAs(parent);
						return "blocked";
					}, outcome -> outcome))).join();
			}, outcome -> "success");
			telemetry.recordNoOpCache("upgrade", "hit");
			telemetry.recordBuildConfig("upgrade_plan_get", "rebuilt");

			assertThat(meters.get("advisor.loop.command")
				.tags("command", "upgrade_plan_get", "outcome", "blocked")
				.timer()
				.count()).isEqualTo(1);
			assertThat(meters.get("advisor.loop.no_op_cache")
				.tags("operation", "upgrade", "outcome", "hit")
				.counter()
				.count()).isEqualTo(1.0);
			assertThat(meters.get("advisor.loop.build_config")
				.tags("command", "upgrade_plan_get", "status", "rebuilt")
				.counter()
				.count()).isEqualTo(1.0);
		}
		finally {
			meters.close();
		}
	}

}
