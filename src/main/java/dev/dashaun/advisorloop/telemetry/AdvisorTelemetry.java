package dev.dashaun.advisorloop.telemetry;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.function.Function;
import java.util.function.Supplier;

@Component
public class AdvisorTelemetry {

	private final ObservationRegistry registry;

	private final MeterRegistry meters;

	public AdvisorTelemetry(ObservationRegistry registry) {
		this(registry, new SimpleMeterRegistry());
	}

	@Autowired
	public AdvisorTelemetry(ObservationRegistry registry, MeterRegistry meters) {
		this.registry = registry;
		this.meters = meters;
	}

	public <T> T observe(String name, String tag, String value, Supplier<T> action, Function<T, String> outcome) {
		Observation observation = Observation.createNotStarted(name, registry)
			.lowCardinalityKeyValue(tag, value)
			.start();
		try (Observation.Scope ignored = observation.openScope()) {
			T result = action.get();
			observation.lowCardinalityKeyValue("outcome", outcome.apply(result));
			return result;
		}
		catch (RuntimeException e) {
			// Command exceptions can carry arguments or local paths.
			observation.lowCardinalityKeyValue("outcome", "error");
			throw e;
		}
		finally {
			observation.stop();
		}
	}

	public void recordNoOpCache(String operation, String outcome) {
		meters.counter("advisor.loop.no_op_cache", "operation", operation, "outcome", outcome).increment();
	}

	public void recordBuildConfig(String command, String status) {
		meters.counter("advisor.loop.build_config", "command", command, "status", status).increment();
	}

	public <T> Supplier<T> propagate(Supplier<T> action) {
		Observation parent = registry.getCurrentObservation();
		if (parent == null) {
			return action;
		}
		return () -> {
			try (Observation.Scope ignored = parent.openScope()) {
				return action.get();
			}
		};
	}

}
