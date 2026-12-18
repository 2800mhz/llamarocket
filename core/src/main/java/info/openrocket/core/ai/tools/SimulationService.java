package info.openrocket.core.ai.tools;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.document.Simulation;
import info.openrocket.core.logging.SimulationAbort;
import info.openrocket.core.logging.Warning;
import info.openrocket.core.logging.WarningSet;
import info.openrocket.core.models.gravity.GravityModelType;
import info.openrocket.core.models.wind.WindModelType;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.simulation.FlightData;
import info.openrocket.core.simulation.FlightDataBranch;
import info.openrocket.core.simulation.FlightDataType;
import info.openrocket.core.simulation.FlightEvent;
import info.openrocket.core.simulation.SimulationOptions;
import info.openrocket.core.simulation.exception.SimulationException;

/**
 * Headless flight-simulation service.
 *
 * <p>Extracted from the former Swing assistant panel so that the MCP server and any
 * other headless client run the exact same simulation code. Every run uses a
 * deterministic configuration (fixed random seed, calm average wind) so repeated
 * runs of the same design produce identical results.
 */
public final class SimulationService {

	/** Fixed seed so repeated simulations of the same design are reproducible. */
	public static final int DETERMINISTIC_RANDOM_SEED = 2800;

	public static final String DISCLAIMER =
			"Simulation results are engineering estimates, not a prediction of actual flight performance.";

	private final Set<Simulation> customConfigured = Collections.synchronizedSet(
			Collections.newSetFromMap(new WeakHashMap<>()));

	/**
	 * Runs the first simulation of the document, creating a default one when the
	 * document has none. Results use SI units and canonical field names.
	 */
	public JsonObject runSimulation(OpenRocketDocument document) {
		ensureDefaultSimulation(document);
		return runSimulation(document, 0);
	}

	/**
	 * Runs the simulation at {@code simulationIndex} (see {@link #listSimulations}).
	 *
	 * @throws IllegalArgumentException when the index does not exist
	 */
	public JsonObject runSimulation(OpenRocketDocument document, int simulationIndex) {
		if (document.getSimulations().isEmpty() && simulationIndex == 0) {
			ensureDefaultSimulation(document);
		}
		Simulation simulation = requireSimulation(document, simulationIndex);
		JsonObject result = new JsonObject();
		try {
			Rocket rocket = document.getRocket();
			FlightConfiguration configuration = rocket.getSelectedConfiguration();
			if (!configuration.hasMotors()) {
				result.addProperty("error", "No motor is assigned to the active flight configuration.");
				result.addProperty("abort_cause", SimulationAbort.Cause.NO_MOTORS_DEFINED.name());
				return result;
			}
			if (!customConfigured.contains(simulation)) {
				configureDeterministic(simulation.getOptions());
			}
			simulation.setFlightConfigurationId(configuration.getId());

			simulation.simulate();
			FlightData data = simulation.getSimulatedData();
			if (data == null) {
				result.addProperty("error", "Simulation produced no flight data.");
				return result;
			}
			if (simulation.getStatus() == Simulation.Status.ABORTED) {
				String abortDetail = findAbortDetail(data);
				if (!Double.isFinite(data.getMaxAltitude())) {
					result.addProperty("error", "Simulation aborted: " + abortDetail);
					result.addProperty("abort_cause", abortDetail);
					return result;
				}
			}
			return extractFlightData(simulation, simulationIndex, data);
		} catch (SimulationException e) {
			result.addProperty("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
			return result;
		}
	}

	/**
	 * Applies validated SI condition overrides to a simulation's options and
	 * marks the simulation so subsequent runs preserve those overrides.
	 */
	public JsonObject setSimulationConditions(OpenRocketDocument document, int simulationIndex,
			Map<String, Object> conditions) {
		if (conditions == null || conditions.isEmpty()) {
			throw new IllegalArgumentException("At least one condition must be provided.");
		}
		if (document.getSimulations().isEmpty() && simulationIndex == 0) {
			ensureDefaultSimulation(document);
		}
		Simulation simulation = requireSimulation(document, simulationIndex);
		SimulationOptions opts = simulation.getOptions();

		// Validate all entries before mutating options.
		for (Map.Entry<String, Object> entry : conditions.entrySet()) {
			validateCondition(entry.getKey(), entry.getValue());
		}

		if (!customConfigured.contains(simulation)) {
			configureDeterministic(opts);
		}
		customConfigured.add(simulation);

		for (Map.Entry<String, Object> entry : conditions.entrySet()) {
			applyCondition(opts, entry.getKey(), entry.getValue());
		}
		return summarizeConditions(simulation, simulationIndex, opts);
	}

	private static void validateCondition(String key, Object value) {
		if (value == null) {
			throw new IllegalArgumentException("Condition '" + key + "' cannot be null.");
		}
		switch (key) {
			case "launch_rod_length_m" -> requireFinite(key, value, 0.0, null);
			case "launch_rod_angle_deg" -> requireFinite(key, value, -90.0, 90.0);
			case "launch_rod_direction_deg", "wind_direction_deg" -> requireFinite(key, value, null, null);
			case "launch_altitude_m" -> requireFinite(key, value, -500.0, 100000.0);
			case "launch_temperature_k" -> requireFinite(key, value, 1.0, null);
			case "launch_pressure_pa" -> requireFinite(key, value, 1.0, null);
			case "wind_speed_m_s", "wind_deviation_m_s" -> requireFinite(key, value, 0.0, null);
			case "constant_gravity_m_s2" -> requireFinite(key, value, 0.0, null);
			case "max_flight_time_s" -> requireFinite(key, value, 1.0, null);
			case "wind_model" -> parseWindModel(String.valueOf(value));
			case "gravity_model" -> parseGravityModel(String.valueOf(value));
			case "random_seed" -> toInt(key, value);
			default -> throw new IllegalArgumentException("Unknown simulation condition: " + key);
		}
	}

	private static void applyCondition(SimulationOptions opts, String key, Object value) {
		switch (key) {
			case "launch_rod_length_m" -> opts.setLaunchRodLength(toDouble(value));
			case "launch_rod_angle_deg" -> opts.setLaunchRodAngle(Math.toRadians(toDouble(value)));
			case "launch_rod_direction_deg" -> opts.setLaunchRodDirection(Math.toRadians(toDouble(value)));
			case "launch_altitude_m" -> opts.setLaunchAltitude(toDouble(value));
			case "launch_temperature_k" -> opts.setLaunchTemperature(toDouble(value));
			case "launch_pressure_pa" -> opts.setLaunchPressure(toDouble(value));
			case "wind_model" -> opts.setWindModelType(parseWindModel(String.valueOf(value)));
			case "wind_speed_m_s" -> opts.setWindSpeedAverage(toDouble(value));
			case "wind_direction_deg" -> opts.setWindDirection(Math.toRadians(toDouble(value)));
			case "wind_deviation_m_s" -> opts.setWindSpeedDeviation(toDouble(value));
			case "gravity_model" -> opts.setGravityModelType(parseGravityModel(String.valueOf(value)));
			case "constant_gravity_m_s2" -> opts.setConstantGravity(toDouble(value));
			case "max_flight_time_s" -> opts.setMaxSimulationTime(toDouble(value));
			case "random_seed" -> {
				opts.setRandomSeed(toInt(key, value));
				opts.setRandomSeedFixed(true);
			}
			default -> throw new IllegalArgumentException("Unknown simulation condition: " + key);
		}
	}

	private static JsonObject summarizeConditions(Simulation simulation, int index, SimulationOptions opts) {
		JsonObject result = new JsonObject();
		result.addProperty("id", String.valueOf(index));
		result.addProperty("name", simulation.getName());
		JsonObject cond = new JsonObject();
		cond.addProperty("launch_rod_length_m", opts.getLaunchRodLength());
		cond.addProperty("launch_rod_angle_deg", Math.toDegrees(opts.getLaunchRodAngle()));
		cond.addProperty("launch_rod_direction_deg", Math.toDegrees(opts.getLaunchRodDirection()));
		cond.addProperty("launch_altitude_m", opts.getLaunchAltitude());
		cond.addProperty("launch_temperature_k", opts.getLaunchTemperature());
		cond.addProperty("launch_pressure_pa", opts.getLaunchPressure());
		cond.addProperty("wind_model", opts.getWindModelType().name());
		cond.addProperty("wind_speed_m_s", opts.getAverageWindModel().getAverage());
		cond.addProperty("wind_direction_deg", Math.toDegrees(opts.getAverageWindModel().getDirection()));
		cond.addProperty("wind_deviation_m_s", opts.getAverageWindModel().getStandardDeviation());
		cond.addProperty("gravity_model", opts.getGravityModelType().name());
		cond.addProperty("constant_gravity_m_s2", opts.getConstantGravity());
		cond.addProperty("max_flight_time_s", opts.getMaxSimulationTime());
		cond.addProperty("random_seed", opts.getRandomSeed());
		result.add("conditions", cond);
		return result;
	}

	private static double requireFinite(String key, Object raw, Double min, Double max) {
		if (!(raw instanceof Number)) {
			try {
				Double.parseDouble(String.valueOf(raw));
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("Condition '" + key + "' must be a number.");
			}
		}
		double d = toDouble(raw);
		if (!Double.isFinite(d)) {
			throw new IllegalArgumentException("Condition '" + key + "' must be finite.");
		}
		if (min != null && d < min) {
			throw new IllegalArgumentException("Condition '" + key + "' must be >= " + min + " (got " + d + ").");
		}
		if (max != null && d > max) {
			throw new IllegalArgumentException("Condition '" + key + "' must be <= " + max + " (got " + d + ").");
		}
		return d;
	}

	private static double toDouble(Object raw) {
		return raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw));
	}

	private static int toInt(String key, Object raw) {
		if (raw instanceof Integer i) {
			return i;
		}
		if (raw instanceof Long l) {
			return Math.toIntExact(l);
		}
		if (raw instanceof Number n) {
			double d = n.doubleValue();
			if (!Double.isFinite(d) || Math.rint(d) != d) {
				throw new IllegalArgumentException("Condition '" + key + "' must be an integer.");
			}
			return (int) d;
		}
		try {
			return Integer.parseInt(String.valueOf(raw).trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Condition '" + key + "' must be an integer.");
		}
	}

	private static WindModelType parseWindModel(String raw) {
		String upper = raw.trim().toUpperCase(Locale.ROOT);
		if ("AVERAGE".equals(upper)) {
			return WindModelType.AVERAGE;
		}
		if ("MULTI_LEVEL".equals(upper)) {
			return WindModelType.MULTI_LEVEL;
		}
		throw new IllegalArgumentException("wind_model must be AVERAGE or MULTI_LEVEL (got '" + raw + "').");
	}

	private static GravityModelType parseGravityModel(String raw) {
		String upper = raw.trim().toUpperCase(Locale.ROOT);
		if ("WGS".equals(upper)) {
			return GravityModelType.WGS;
		}
		if ("CONSTANT".equals(upper)) {
			return GravityModelType.CONSTANT;
		}
		throw new IllegalArgumentException("gravity_model must be WGS or CONSTANT (got '" + raw + "').");
	}

	/**
	 * Reads existing simulation results without running the simulator.
	 */
	public JsonObject getSimulationResults(OpenRocketDocument document, int simulationIndex) {
		Simulation simulation = requireSimulation(document, simulationIndex);
		FlightData data = simulation.getSimulatedData();
		if (data == null || (!simulation.hasSummaryData() && data.getBranchCount() == 0)) {
			JsonObject empty = new JsonObject();
			empty.addProperty("error", "Simulation " + simulationIndex + " ('" + simulation.getName()
					+ "') has not been run yet.");
			return empty;
		}
		return extractFlightData(simulation, simulationIndex, data);
	}

	/**
	 * Configures an options set for reproducible runs: fixed random seed and a
	 * calm average wind model (standard deviation zero).
	 */
	public void configureDeterministic(SimulationOptions options) {
		options.setRandomSeed(DETERMINISTIC_RANDOM_SEED);
		options.setRandomSeedFixed(true);
		options.setWindModelType(WindModelType.AVERAGE);
		options.getAverageWindModel().setStandardDeviation(0.0);
	}

	/** Lists the document's simulations with stable index-based ids. */
	public static JsonArray listSimulations(OpenRocketDocument document) {
		JsonArray array = new JsonArray();
		if (document == null) {
			return array;
		}
		for (int i = 0; i < document.getSimulations().size(); i++) {
			Simulation simulation = document.getSimulations().get(i);
			JsonObject entry = new JsonObject();
			entry.addProperty("id", String.valueOf(i));
			entry.addProperty("name", simulation.getName());
			entry.addProperty("status", normalizeStatus(simulation.getStatus()));
			entry.addProperty("flight_configuration", simulation.getFlightConfigurationId().toString());
			if (simulation.hasSummaryData() && simulation.getSimulatedData() != null) {
				addFinite(entry, "apogee_m", simulation.getSimulatedData().getMaxAltitude());
			}
			array.add(entry);
		}
		return array;
	}

	public static Simulation ensureDefaultSimulation(OpenRocketDocument document) {
		if (document.getSimulations().isEmpty()) {
			Simulation simulation = new Simulation(document.getRocket());
			simulation.setName("LlamaRocket Simulation");
			document.addSimulation(simulation);
		}
		return document.getSimulations().get(0);
	}

	public static Simulation requireSimulation(OpenRocketDocument document, int simulationIndex) {
		if (simulationIndex < 0 || simulationIndex >= document.getSimulations().size()) {
			throw new IllegalArgumentException("simulation_id " + simulationIndex
					+ " does not exist; this document has " + document.getSimulations().size()
					+ " simulation(s).");
		}
		return document.getSimulations().get(simulationIndex);
	}

	private static JsonObject extractFlightData(Simulation simulation, int simulationIndex, FlightData data) {
		JsonObject result = new JsonObject();
		result.addProperty("id", String.valueOf(simulationIndex));
		result.addProperty("name", simulation.getName());
		result.addProperty("status", normalizeStatus(simulation.getStatus()));

		addFinite(result, "apogee_m", data.getMaxAltitude());
		addFinite(result, "max_velocity_m_s", data.getMaxVelocity());
		addFinite(result, "time_to_apogee_s", data.getTimeToApogee());
		addFinite(result, "flight_time_s", data.getFlightTime());
		addFinite(result, "max_acceleration_m_s2", data.getMaxAcceleration());
		addFinite(result, "max_mach", data.getMaxMachNumber());
		addFinite(result, "launch_rod_velocity_m_s", data.getLaunchRodVelocity());
		addFinite(result, "deployment_velocity_m_s", data.getDeploymentVelocity());
		addFinite(result, "ground_hit_velocity_m_s", data.getGroundHitVelocity());

		JsonObject launch = new JsonObject();
		if (data.getBranchCount() > 0) {
			FlightDataBranch mainBranch = data.getBranch(0);
			addFinite(result, "min_stability_calibers", mainBranch.getMinimum(FlightDataType.TYPE_STABILITY));
			addFinite(result, "max_stability_calibers", mainBranch.getMaximum(FlightDataType.TYPE_STABILITY));
			if (mainBranch.getLength() > 0) {
				double launchMass = mainBranch.getByIndex(FlightDataType.TYPE_MASS, 0);
				double launchCg = mainBranch.getByIndex(FlightDataType.TYPE_CG_LOCATION, 0);
				double launchCp = mainBranch.getByIndex(FlightDataType.TYPE_CP_LOCATION, 0);
				double launchStab = mainBranch.getByIndex(FlightDataType.TYPE_STABILITY, 0);
				addFinite(result, "launch_mass_kg", launchMass);
				addFinite(result, "launch_cg_m", launchCg);
				addFinite(result, "launch_cp_m", launchCp);
				addFinite(launch, "mass_kg", launchMass);
				addFinite(launch, "cg_m", launchCg);
				addFinite(launch, "cp_m", launchCp);
				addFinite(launch, "stability_calibers", launchStab);
			}
		}
		result.add("launch", launch);

		JsonArray warnings = new JsonArray();
		WarningSet warningSet = data.getWarningSet();
		if (warningSet != null && !warningSet.isEmpty()) {
			for (Warning warning : warningSet) {
				warnings.add(warning.toString());
			}
		}
		result.add("warnings", warnings);

		JsonArray events = new JsonArray();
		if (data.getBranchCount() > 0) {
			for (FlightEvent event : data.getBranch(0).getEvents()) {
				events.add(event.getType().toString() + " at " + String.format(java.util.Locale.ROOT, "%.2f", event.getTime()) + "s");
			}
		}
		result.add("events", events);
		result.addProperty("disclaimer", DISCLAIMER);
		return result;
	}

	private static String normalizeStatus(Simulation.Status status) {
		if (status == null) {
			return "never";
		}
		return switch (status) {
			case UPTODATE, LOADED, EXTERNAL -> "simulated";
			case OUTDATED, ABORTED -> "outdated";
			case NOT_SIMULATED, CANT_RUN -> "never";
		};
	}

	private static String findAbortDetail(FlightData data) {
		for (int b = 0; b < data.getBranchCount(); b++) {
			FlightEvent abortEvent = data.getBranch(b).getFirstEvent(FlightEvent.Type.SIM_ABORT);
			if (abortEvent != null && abortEvent.getData() != null) {
				return abortEvent.getData().toString();
			}
		}
		return "ABORTED";
	}

	private static void addFinite(JsonObject target, String key, double value) {
		if (Double.isFinite(value)) {
			target.addProperty(key, value);
		}
	}
}
