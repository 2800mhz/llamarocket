package info.openrocket.mcp.tools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import info.openrocket.core.ai.tools.SimulationService;
import info.openrocket.mcp.DocumentStore.MutationOutcome;
import info.openrocket.mcp.ErrorCode;
import info.openrocket.mcp.JsonMaps;
import info.openrocket.mcp.ServerContext;
import info.openrocket.mcp.ToolArgs;
import info.openrocket.mcp.ToolErrors;
import info.openrocket.mcp.ToolException;
import info.openrocket.mcp.ToolResults;
import info.openrocket.mcp.ToolSchemas;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;

/**
 * Flight-simulation tools ({@code list_simulations} and {@code run_simulation}
 * in Phase 1; {@code get_simulation_results} and {@code set_simulation_conditions}
 * join in Phase 2).
 */
public final class SimulationTools {

	private SimulationTools() {
	}

	public static List<SyncToolSpecification> specifications(ServerContext ctx) {
		return List.of(
				spec(listSimulationsTool(), (ex, req) -> safeCall("list_simulations", () -> listSimulations(ctx, req))),
				spec(getSimulationResultsTool(), (ex, req) -> safeCall("get_simulation_results", () -> getSimulationResults(ctx, req))),
				spec(setSimulationConditionsTool(), (ex, req) -> safeCall("set_simulation_conditions", () -> setSimulationConditions(ctx, req))),
				spec(runSimulationTool(), (ex, req) -> safeCall("run_simulation", () -> runSimulation(ctx, req)))
		);
	}

	private static SyncToolSpecification spec(Tool tool,
			java.util.function.BiFunction<io.modelcontextprotocol.server.McpSyncServerExchange, CallToolRequest, CallToolResult> fn) {
		return SyncToolSpecification.builder().tool(tool).callHandler(fn).build();
	}

	private static CallToolResult safeCall(String toolName, java.util.concurrent.Callable<CallToolResult> action) {
		try {
			return action.call();
		} catch (ToolException e) {
			return ToolErrors.fromToolException(e);
		} catch (Throwable t) {
			return ToolErrors.fromUnexpected(toolName, t);
		}
	}

	private static Tool listSimulationsTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		return ToolSchemas.readOnlyTool(
				"list_simulations",
				"List Simulations",
				"List all simulations defined in a rocket document along with their index-based simulation_id, "
						+ "status ('never', 'simulated', or 'outdated'), flight configuration, and apogee_m if simulated.",
				ToolSchemas.objectSchema(props, List.of("doc_id")));
	}

	private static Tool getSimulationResultsTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("simulation_id", ToolSchemas.stringProp(
				"Optional 0-based simulation_id from list_simulations. Defaults to '0'."));
		return ToolSchemas.readOnlyTool(
				"get_simulation_results",
				"Get Simulation Results",
				"Read previously computed flight simulation metrics in SI units (apogee_m, max_velocity_m_s, "
						+ "stability, events, warnings) without re-running the simulator.",
				ToolSchemas.objectSchema(props, List.of("doc_id")));
	}

	private static Tool setSimulationConditionsTool() {
		Map<String, Object> condProps = new LinkedHashMap<>();
		condProps.put("launch_rod_length_m", ToolSchemas.numberProp("Launch rod length in meters (m, >= 0).", 0.0, null));
		condProps.put("launch_rod_angle_deg", ToolSchemas.numberProp("Launch rod angle from vertical in degrees (-90..90).", -90.0, 90.0));
		condProps.put("launch_rod_direction_deg", ToolSchemas.numberProp("Launch rod azimuth in degrees.", null, null));
		condProps.put("launch_altitude_m", ToolSchemas.numberProp("Launch site altitude in meters (m).", -500.0, 100000.0));
		condProps.put("launch_temperature_k", ToolSchemas.numberProp("Launch ambient temperature in kelvin (K, > 0).", 1.0, null));
		condProps.put("launch_pressure_pa", ToolSchemas.numberProp("Launch ambient pressure in pascals (Pa, > 0).", 1.0, null));
		condProps.put("wind_model", ToolSchemas.enumProp("Wind model type: AVERAGE or MULTI_LEVEL.", List.of("AVERAGE", "MULTI_LEVEL")));
		condProps.put("wind_speed_m_s", ToolSchemas.numberProp("Average wind speed in m/s (>= 0).", 0.0, null));
		condProps.put("wind_direction_deg", ToolSchemas.numberProp("Wind direction in degrees.", null, null));
		condProps.put("wind_deviation_m_s", ToolSchemas.numberProp("Wind speed standard deviation in m/s (>= 0).", 0.0, null));
		condProps.put("gravity_model", ToolSchemas.enumProp("Gravity model: WGS or CONSTANT.", List.of("WGS", "CONSTANT")));
		condProps.put("constant_gravity_m_s2", ToolSchemas.numberProp("Constant gravity acceleration in m/s^2 (>= 0).", 0.0, null));
		condProps.put("max_flight_time_s", ToolSchemas.numberProp("Maximum simulation time in seconds (>= 1).", 1.0, null));
		condProps.put("random_seed", ToolSchemas.integerProp("Fixed PRNG seed for simulation.", null, null));

		Map<String, Object> condSchema = ToolSchemas.objectSchema(condProps, List.of());

		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("simulation_id", ToolSchemas.stringProp(
				"Optional 0-based simulation_id from list_simulations. Defaults to '0' (creating one if none exists)."));
		props.put("conditions", condSchema);
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"set_simulation_conditions",
				"Set Simulation Conditions",
				"Configure launch rod, atmosphere, wind, gravity, or random seed for a simulation using SI units.",
				ToolSchemas.objectSchema(props, List.of("doc_id", "conditions")),
				false,
				true);
	}

	private static Tool runSimulationTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("simulation_id", ToolSchemas.stringProp(
				"Optional 0-based simulation_id from list_simulations. Defaults to '0' (creating a default simulation if none exists)."));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"run_simulation",
				"Run Flight Simulation",
				"Run OpenRocket's 6-DOF flight simulator with deterministic settings (fixed random seed, calm average wind "
						+ "unless overridden) and return flight metrics in SI units (apogee_m, max_velocity_m_s, stability, "
						+ "events, warnings). Simulation results are engineering estimates, not a prediction of actual flight performance.",
				ToolSchemas.objectSchema(props, List.of("doc_id")),
				false,
				false);
	}

	private static CallToolResult listSimulations(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id from new_document or open_document.");

		return ctx.documents().read(docId, managed -> {
			JsonArray sims = SimulationService.listSimulations(managed.document());
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.put("simulations", JsonMaps.toList(sims));
			return ToolResults.ok(
					"Document " + managed.id() + " has " + sims.size() + " simulation(s).",
					payload);
		});
	}

	private static CallToolResult getSimulationResults(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id from new_document or open_document.");
		String simIdStr = ToolArgs.optionalString(args, "simulation_id",
				"Pass simulation_id as a 0-based index string from list_simulations (for example '0').");
		int simIndex = parseSimulationIndex(simIdStr);

		return ctx.documents().read(docId, managed -> {
			int total = managed.document().getSimulations().size();
			if (simIndex < 0 || simIndex >= total) {
				throw new ToolException(
						ErrorCode.NO_SIMULATION,
						"Simulation '" + simIndex + "' does not exist in document " + docId
								+ " (document has " + total + " simulation(s)).",
						"Call list_simulations(doc_id=\"" + docId + "\") or run_simulation(doc_id=\"" + docId + "\") first.",
						Map.of("simulation_count", total));
			}
			JsonObject result = ctx.simulationService().getSimulationResults(managed.document(), simIndex);
			if (result.has("error")) {
				throw new ToolException(
						ErrorCode.NO_SIMULATION,
						result.get("error").getAsString(),
						"Call run_simulation(doc_id=\"" + docId + "\", simulation_id=\"" + simIndex + "\") first.");
			}
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.putAll(JsonMaps.toMap(result));
			double apogee = result.has("apogee_m") ? result.get("apogee_m").getAsDouble() : Double.NaN;
			return ToolResults.ok(
					String.format(Locale.ROOT, "Simulation %d (%s): apogee=%.1f m.",
							simIndex, managed.id(), apogee),
					payload);
		});
	}

	private static CallToolResult setSimulationConditions(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id from new_document or open_document.");
		String simIdStr = ToolArgs.optionalString(args, "simulation_id",
				"Pass simulation_id as a 0-based index string from list_simulations (for example '0').");
		Map<String, Object> conditions = ToolArgs.requireMap(args, "conditions",
				"Pass conditions as an object of SI simulation settings (for example {\"wind_speed_m_s\": 2.0}).");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");
		int simIndex = parseSimulationIndex(simIdStr);

		return ctx.documents().mutate(docId, expectedRevision, "set_simulation_conditions", true, managed -> {
			int total = managed.document().getSimulations().size();
			if (simIdStr != null && (simIndex < 0 || simIndex >= total)) {
				throw new ToolException(
						ErrorCode.NO_SIMULATION,
						"Simulation '" + simIdStr + "' does not exist in document " + docId
								+ " (document has " + total + " simulation(s)).",
						"Call list_simulations(doc_id=\"" + docId + "\") or omit simulation_id to configure simulation '0'.",
						Map.of("simulation_count", total));
			}
			JsonObject updated;
			try {
				updated = ctx.simulationService().setSimulationConditions(managed.document(), simIndex, conditions);
			} catch (IllegalArgumentException e) {
				throw new ToolException(
						ErrorCode.INVALID_VALUE,
						e.getMessage(),
						"Check the simulation condition names and ranges in the set_simulation_conditions schema.");
			}
			long nextRevision = managed.revision() + 1;
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", nextRevision);
			payload.putAll(JsonMaps.toMap(updated));
			return MutationOutcome.changed(ToolResults.ok(
					"Updated simulation " + simIndex + " conditions on " + managed.id()
							+ " (revision=" + nextRevision + ").",
					payload));
		});
	}

	private static CallToolResult runSimulation(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id from new_document or open_document.");
		String simIdStr = ToolArgs.optionalString(args, "simulation_id",
				"Pass simulation_id as a 0-based index string from list_simulations (for example '0').");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");

		int simIndex = parseSimulationIndex(simIdStr);

		return ctx.documents().mutate(docId, expectedRevision, "run_simulation", true, managed -> {
			int total = managed.document().getSimulations().size();
			if (simIdStr != null && (simIndex < 0 || simIndex >= total)) {
				throw new ToolException(
						ErrorCode.NO_SIMULATION,
						"Simulation '" + simIdStr + "' does not exist in document " + docId
								+ " (document has " + total + " simulation(s)).",
						"Call list_simulations(doc_id=\"" + docId + "\") or omit simulation_id to run default simulation '0'.",
						Map.of("simulation_count", total));
			}

			JsonObject result = simIdStr == null
					? ctx.simulationService().runSimulation(managed.document())
					: ctx.simulationService().runSimulation(managed.document(), simIndex);

			if (result.has("error")) {
				String message = result.get("error").getAsString();
				throw new ToolException(
						ErrorCode.SIMULATION_FAILED,
						message,
						"Assign a fitting motor to a motor mount (or open a design with a motor configured) and retry run_simulation.");
			}

			long nextRevision = managed.revision() + 1;
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", nextRevision);
			payload.putAll(JsonMaps.toMap(result));

			double apogee = result.has("apogee_m") ? result.get("apogee_m").getAsDouble() : Double.NaN;
			double maxVel = result.has("max_velocity_m_s") ? result.get("max_velocity_m_s").getAsDouble() : Double.NaN;
			String summary = String.format(Locale.ROOT,
					"Simulated %s (revision=%d): apogee=%.1f m, max_velocity=%.1f m/s.",
					managed.id(), nextRevision, apogee, maxVel);
			return MutationOutcome.changed(ToolResults.ok(summary, payload));
		});
	}

	public static int parseSimulationIndex(String simIdStr) {
		if (simIdStr == null || simIdStr.isBlank()) {
			return 0;
		}
		try {
			int idx = Integer.parseInt(simIdStr.trim());
			if (idx < 0) {
				throw new NumberFormatException("negative");
			}
			return idx;
		} catch (NumberFormatException e) {
			throw new ToolException(
					ErrorCode.NO_SIMULATION,
					"Invalid simulation_id '" + simIdStr + "'; simulation IDs are non-negative integer strings ('0', '1', ...).",
					"Call list_simulations to inspect valid simulation IDs, or omit simulation_id.");
		}
	}
}
