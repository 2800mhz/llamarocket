package info.openrocket.core.ai.tools;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import info.openrocket.core.database.motor.ThrustCurveMotorSet;
import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.document.OpenRocketDocumentFactory;
import info.openrocket.core.motor.Motor;
import info.openrocket.core.motor.MotorConfiguration;
import info.openrocket.core.motor.ThrustCurveMotor;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.FlightConfigurationId;
import info.openrocket.core.rocketcomponent.MotorMount;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.startup.Application;

/**
 * Deterministic motor search, host-side simulation ranking, and validated motor
 * assignment for headless clients and the MCP server.
 */
public final class MotorService {

	public static final int DEFAULT_SUGGEST_RESULTS = 5;
	public static final int MAX_SUGGEST_RESULTS = 8;
	public static final double DEFAULT_DIAMETER_TOLERANCE_M = 0.0005;
	private static final int CANDIDATE_POOL_FETCH = 48;

	private final DesignService designService = new DesignService();
	private final MotorSelector selector = new MotorSelector();
	private final SimulationService simulationService = new SimulationService();

	/** Searches the OpenRocket motor database with SI filters and deduplication. */
	public JsonObject searchMotors(String query, String impulseClass, Double diameterM,
			double diameterToleranceM, Double lengthMaxM, int limit) {
		String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		String impulseFilter = impulseClass == null ? null : impulseClass.trim().toUpperCase(Locale.ROOT);
		int cap = limit <= 0 ? 30 : Math.min(limit, 100);

		Map<String, ThrustCurveMotor> unique = new LinkedHashMap<>();
		for (ThrustCurveMotorSet set : Application.getThrustCurveMotorSetDatabase().getMotorSets()) {
			for (ThrustCurveMotor motor : set.getMotors()) {
				if (!matchesQuery(motor, q)) {
					continue;
				}
				if (impulseFilter != null && !impulseFilter.isEmpty()
						&& !impulseFilter.equals(impulseClassLetter(motor.getTotalImpulseEstimate()))) {
					continue;
				}
				if (diameterM != null && Math.abs(motor.getDiameter() - diameterM) > diameterToleranceM) {
					continue;
				}
				if (lengthMaxM != null && motor.getLength() > lengthMaxM) {
					continue;
				}
				String key = motor.getDesignation().trim().toLowerCase(Locale.ROOT);
				unique.putIfAbsent(key, motor);
			}
		}

		List<ThrustCurveMotor> sorted = new ArrayList<>(unique.values());
		sorted.sort(Comparator
				.comparingDouble(ThrustCurveMotor::getTotalImpulseEstimate)
				.thenComparing((ThrustCurveMotor m) -> m.getDesignation()));
		if (sorted.size() > cap) {
			sorted = sorted.subList(0, cap);
		}

		JsonArray motorsArray = new JsonArray();
		for (ThrustCurveMotor motor : sorted) {
			JsonObject item = new JsonObject();
			item.addProperty("designation", motor.getDesignation());
			item.addProperty("total_impulse_ns", motor.getTotalImpulseEstimate());
			item.addProperty("avg_thrust_n", motor.getAverageThrustEstimate());
			item.addProperty("max_thrust_n", motor.getMaxThrustEstimate());
			item.addProperty("diameter_m", motor.getDiameter());
			item.addProperty("length_m", motor.getLength());
			item.addProperty("launch_mass_kg", motor.getLaunchMass());
			item.addProperty("burn_time_s", motor.getBurnTimeEstimate());
			if (motor.getManufacturer() != null) {
				item.addProperty("manufacturer", motor.getManufacturer().getSimpleName());
			}
			motorsArray.add(item);
		}

		JsonObject result = new JsonObject();
		result.addProperty("count", motorsArray.size());
		result.add("motors", motorsArray);
		return result;
	}

	/**
	 * Filters fitting motors deterministically and simulates the top candidates
	 * on a {@code copyWithOriginalID()} clone without mutating {@code document}.
	 */
	public JsonObject suggestMotors(OpenRocketDocument document, String mountComponentId,
			Double targetApogeeM, int maxResults) {
		Rocket rocket = document.getRocket();
		MotorMount mount = resolveMotorMount(rocket, mountComponentId);
		RocketComponent mountComp = (RocketComponent) mount;
		int cap = Math.max(1, Math.min(maxResults <= 0 ? DEFAULT_SUGGEST_RESULTS : maxResults, MAX_SUGGEST_RESULTS));

		List<ThrustCurveMotor> allMotors = allDatabaseMotors();
		FlightConfiguration config = rocket.getSelectedConfiguration();
		config.update();
		double target = targetApogeeM != null ? targetApogeeM : Double.NaN;
		int poolFetch = targetApogeeM != null ? CANDIDATE_POOL_FETCH : cap;
		MotorSelector.Plan plan = selector.select(config, mount, allMotors, target, poolFetch);
		List<MotorSelector.Candidate> toSimulate = selectDiverseCandidates(plan.getCandidates(), cap, targetApogeeM != null);

		List<TrialResult> trials = new ArrayList<>();
		for (MotorSelector.Candidate candidate : toSimulate) {
			Double simulatedApogee = simulateCandidate(rocket, mountComp.getID().toString(), candidate.getMotor());
			Double absError = (simulatedApogee != null && targetApogeeM != null)
					? Math.abs(simulatedApogee - targetApogeeM)
					: null;
			trials.add(new TrialResult(candidate, simulatedApogee, absError));
		}

		if (targetApogeeM != null) {
			trials.sort(Comparator
					.comparingDouble((TrialResult t) -> t.absErrorM != null ? t.absErrorM : Double.POSITIVE_INFINITY)
					.thenComparingDouble(t -> t.candidate.getScore())
					.thenComparing(t -> t.candidate.getDesignation()));
		}

		JsonObject pool = new JsonObject();
		pool.addProperty("database", plan.getTotalMotors());
		pool.addProperty("physical_fit", plan.getPhysicalFitCount());
		pool.addProperty("twr_pass", plan.getTwrPassCount());
		pool.addProperty("impulse_ratio_pass", plan.getImpulseRatioPassCount());

		JsonArray candidatesArray = new JsonArray();
		for (int i = 0; i < trials.size(); i++) {
			TrialResult trial = trials.get(i);
			MotorSelector.Candidate c = trial.candidate;
			JsonObject row = new JsonObject();
			row.addProperty("rank", i + 1);
			row.addProperty("designation", c.getDesignation());
			row.addProperty("fits", true);
			if (trial.simulatedApogeeM != null) {
				row.addProperty("simulated_apogee_m", trial.simulatedApogeeM);
			}
			if (trial.absErrorM != null) {
				row.addProperty("abs_error_m", trial.absErrorM);
			}
			row.addProperty("avg_twr", c.getAverageTwr());
			row.addProperty("impulse_ratio_ns_per_kg", c.getImpulseRatioNsPerKg());
			row.addProperty("total_impulse_ns", c.getTotalImpulseNs());
			row.addProperty("score", c.getScore());
			candidatesArray.add(row);
		}

		JsonObject result = new JsonObject();
		result.addProperty("mount_id", mountComp.getID().toString());
		if (targetApogeeM != null) {
			result.addProperty("target_apogee_m", targetApogeeM);
		}
		result.add("pool", pool);
		result.add("candidates", candidatesArray);
		result.addProperty("method", "fit+TWR+impulse-ratio filter, then host-side simulation on a rocket copy");
		result.addProperty("disclaimer", SimulationService.DISCLAIMER);
		return result;
	}

	/** Outcome of {@link #assignMotor}. */
	public record AssignResult(boolean changed, String mountId, String designation,
			String configId, double diameterM, double lengthM) {}

	/**
	 * Validates mount type, motor existence, and physical fit, then assigns the
	 * motor idempotently on {@code rocket}.
	 */
	public AssignResult assignMotor(Rocket rocket, String componentId, String designation, String configId) {
		RocketComponent component = designService.requireComponent(rocket, componentId);
		if (!(component instanceof MotorMount mount)) {
			throw new NotAMountException("Component '" + component.getName() + "' ("
					+ component.getClass().getSimpleName() + ") is not a MotorMount.");
		}
		ThrustCurveMotor motor = findMotorByDesignation(designation);
		if (motor == null) {
			throw new MotorNotFoundException("Motor '" + designation + "' was not found in the database.",
					nearestMotorDesignations(designation, 5));
		}

		double mountDia = mount.getMotorMountDiameter();
		double maxDia = mountDia + MotorSelector.DIAMETER_TOLERANCE_M;
		if (Double.isFinite(mountDia) && mountDia > 0 && motor.getDiameter() > maxDia) {
			throw new MotorDoesNotFitException(
					String.format(Locale.ROOT,
							"Motor %s diameter (%.1f mm) exceeds mount diameter (%.1f mm + 0.5 mm tolerance).",
							motor.getDesignation(), motor.getDiameter() * 1000.0, mountDia * 1000.0),
					mountDia, mount.getLength());
		}
		double mountLen = mount.getLength();
		double allowedLen = mountLen + Math.max(0.0, mount.getMotorOverhang())
				+ MotorSelector.LENGTH_OVERHANG_ALLOWANCE_M;
		if (Double.isFinite(allowedLen) && allowedLen > 0 && motor.getLength() > allowedLen) {
			throw new MotorDoesNotFitException(
					String.format(Locale.ROOT,
							"Motor %s length (%.1f mm) exceeds mount capacity (%.1f mm).",
							motor.getDesignation(), motor.getLength() * 1000.0, allowedLen * 1000.0),
					mountDia, mountLen);
		}

		FlightConfiguration config = resolveOrCreateConfiguration(rocket, configId);
		MotorConfiguration existing = mount.getMotorConfig(config.getId());
		if (existing != null && existing.getMotor() != null
				&& existing.getMotor().getDesignation().equalsIgnoreCase(motor.getDesignation())) {
			return new AssignResult(false, component.getID().toString(), motor.getDesignation(),
					config.getId().toString(), motor.getDiameter(), motor.getLength());
		}

		MotorConfiguration nextConfig = new MotorConfiguration(mount, config.getId());
		nextConfig.setMotor(motor);
		mount.setMotorConfig(nextConfig, config.getId());
		config.update();
		return new AssignResult(true, component.getID().toString(), motor.getDesignation(),
				config.getId().toString(), motor.getDiameter(), motor.getLength());
	}

	private Double simulateCandidate(Rocket originalRocket, String mountId, Motor motor) {
		try {
			Rocket clone = (Rocket) originalRocket.copyWithOriginalID();
			clone.enableEvents();
			RocketComponent mountComp = designService.findById(clone, mountId);
			if (!(mountComp instanceof MotorMount mount)) {
				return null;
			}
			FlightConfiguration config = resolveOrCreateConfiguration(clone, null);
			config.update();
			config.setAllStages();
			MotorConfiguration mc = new MotorConfiguration(mount, config.getId());
			mc.setMotor(motor);
			mount.setMotorConfig(mc, config.getId());
			config.update();

			OpenRocketDocument tempDoc = OpenRocketDocumentFactory.createDocumentFromRocket(clone);
			JsonObject sim = simulationService.runSimulation(tempDoc);
			if (sim.has("apogee_m")) {
				return sim.get("apogee_m").getAsDouble();
			}
		} catch (Exception ignored) {
			// Candidate failed to simulate cleanly; caller ranks valid simulations first.
		}
		return null;
	}

	private MotorMount resolveMotorMount(Rocket rocket, String mountComponentId) {
		if (mountComponentId != null && !mountComponentId.isBlank()) {
			RocketComponent comp = designService.requireComponent(rocket, mountComponentId);
			if (!(comp instanceof MotorMount mount)) {
				throw new NotAMountException("Component '" + comp.getName() + "' is not a MotorMount.");
			}
			return mount;
		}
		for (RocketComponent comp : rocket) {
			if (comp instanceof MotorMount mount && mount.isMotorMount()) {
				return mount;
			}
		}
		for (RocketComponent comp : rocket) {
			if (comp instanceof MotorMount mount) {
				return mount;
			}
		}
		throw new NotAMountException("No MotorMount component exists in the rocket.");
	}

	private static FlightConfiguration resolveOrCreateConfiguration(Rocket rocket, String configId) {
		if (configId == null || configId.isBlank()) {
			FlightConfiguration selected = rocket.getSelectedConfiguration();
			if (!FlightConfigurationId.DEFAULT_VALUE_FCID.equals(selected.getId())) {
				return selected;
			}
			for (FlightConfiguration fc : rocket.getFlightConfigurations()) {
				if (!FlightConfigurationId.DEFAULT_VALUE_FCID.equals(fc.getId())) {
					rocket.setSelectedConfiguration(fc.getId());
					return fc;
				}
			}
			FlightConfiguration created = rocket.createFlightConfiguration(new FlightConfigurationId());
			created.setAllStages();
			rocket.setSelectedConfiguration(created.getId());
			return created;
		}
		for (FlightConfiguration fc : rocket.getFlightConfigurations()) {
			if (fc.getId().toString().equals(configId)) {
				return fc;
			}
		}
		FlightConfigurationId parsed = new FlightConfigurationId(configId);
		return rocket.getFlightConfiguration(parsed);
	}

	private static List<ThrustCurveMotor> allDatabaseMotors() {
		List<ThrustCurveMotor> list = new ArrayList<>();
		for (ThrustCurveMotorSet set : Application.getThrustCurveMotorSetDatabase().getMotorSets()) {
			list.addAll(set.getMotors());
		}
		return list;
	}

	private static ThrustCurveMotor findMotorByDesignation(String designation) {
		String target = designation == null ? "" : designation.trim();
		for (ThrustCurveMotorSet set : Application.getThrustCurveMotorSetDatabase().getMotorSets()) {
			for (ThrustCurveMotor m : set.getMotors()) {
				if (m.getDesignation().equalsIgnoreCase(target)) {
					return m;
				}
			}
		}
		return null;
	}

	private static List<String> nearestMotorDesignations(String query, int max) {
		String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		List<String> matches = new ArrayList<>();
		for (ThrustCurveMotorSet set : Application.getThrustCurveMotorSetDatabase().getMotorSets()) {
			for (ThrustCurveMotor m : set.getMotors()) {
				String d = m.getDesignation();
				if (d != null && (q.isEmpty() || d.toLowerCase(Locale.ROOT).contains(q))
						&& !matches.contains(d)) {
					matches.add(d);
					if (matches.size() >= max) {
						return matches;
					}
				}
			}
		}
		return matches;
	}

	private static List<MotorSelector.Candidate> selectDiverseCandidates(
			List<MotorSelector.Candidate> candidates, int cap, boolean spreadByImpulseRatio) {
		if (!spreadByImpulseRatio || candidates.size() <= cap) {
			return candidates.size() <= cap ? candidates : candidates.subList(0, cap);
		}
		List<MotorSelector.Candidate> byRatio = new ArrayList<>(candidates);
		byRatio.sort(Comparator
				.comparingDouble(MotorSelector.Candidate::getImpulseRatioNsPerKg)
				.thenComparingDouble(MotorSelector.Candidate::getScore)
				.thenComparing(MotorSelector.Candidate::getDesignation));
		List<MotorSelector.Candidate> picked = new ArrayList<>(cap);
		for (int i = 0; i < cap; i++) {
			int idx = (int) Math.round((double) i * (byRatio.size() - 1) / Math.max(1, cap - 1));
			MotorSelector.Candidate c = byRatio.get(idx);
			if (!picked.contains(c)) {
				picked.add(c);
			}
		}
		return picked;
	}

	private static boolean matchesQuery(ThrustCurveMotor motor, String q) {
		if (q.isEmpty()) {
			return true;
		}
		String desig = motor.getDesignation() == null ? "" : motor.getDesignation().toLowerCase(Locale.ROOT);
		String mfg = motor.getManufacturer() == null ? "" : motor.getManufacturer().getSimpleName().toLowerCase(Locale.ROOT);
		return desig.contains(q) || mfg.contains(q);
	}

	public static String impulseClassLetter(double totalImpulseNs) {
		if (totalImpulseNs <= 0.3125) return "1/4A";
		if (totalImpulseNs <= 0.625) return "1/2A";
		if (totalImpulseNs <= 2.5) return "A";
		double threshold = 5.0;
		for (char c = 'B'; c <= 'O'; c++) {
			if (totalImpulseNs <= threshold) {
				return String.valueOf(c);
			}
			threshold *= 2.0;
		}
		return "O+";
	}

	private record TrialResult(MotorSelector.Candidate candidate, Double simulatedApogeeM, Double absErrorM) {}

	public static final class NotAMountException extends RuntimeException {
		public NotAMountException(String message) {
			super(message);
		}
	}

	public static final class MotorNotFoundException extends RuntimeException {
		private final List<String> nearest;

		public MotorNotFoundException(String message, List<String> nearest) {
			super(message);
			this.nearest = List.copyOf(nearest);
		}

		public List<String> nearest() {
			return nearest;
		}
	}

	public static final class MotorDoesNotFitException extends RuntimeException {
		private final double mountDiameterM;
		private final double mountLengthM;

		public MotorDoesNotFitException(String message, double mountDiameterM, double mountLengthM) {
			super(message);
			this.mountDiameterM = mountDiameterM;
			this.mountLengthM = mountLengthM;
		}

		public double mountDiameterM() {
			return mountDiameterM;
		}

		public double mountLengthM() {
			return mountLengthM;
		}
	}
}
