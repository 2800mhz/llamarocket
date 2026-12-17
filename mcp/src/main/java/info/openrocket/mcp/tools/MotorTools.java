package info.openrocket.mcp.tools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonObject;

import info.openrocket.core.ai.tools.MotorService;
import info.openrocket.core.ai.tools.MotorService.AssignResult;
import info.openrocket.core.ai.tools.MotorService.MotorDoesNotFitException;
import info.openrocket.core.ai.tools.MotorService.MotorNotFoundException;
import info.openrocket.core.ai.tools.MotorService.NotAMountException;
import info.openrocket.mcp.DocumentStore.MutationOutcome;
import info.openrocket.mcp.ErrorCode;
import info.openrocket.mcp.JsonMaps;
import info.openrocket.mcp.ServerContext;
import info.openrocket.mcp.ToolArgs;
import info.openrocket.mcp.ToolErrors;
import info.openrocket.mcp.ToolException;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import info.openrocket.mcp.ToolResults;
import info.openrocket.mcp.ToolSchemas;

/**
 * Motor database search, deterministic host-side simulation ranking, and
 * validated motor assignment tools.
 */
public final class MotorTools {

	private static final int DEFAULT_SEARCH_LIMIT = 30;
	private static final int MAX_SEARCH_LIMIT = 100;
	private static final List<String> IMPULSE_CLASSES = List.of(
			"A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M", "N", "O");

	private MotorTools() {
	}

	public static List<SyncToolSpecification> specifications(ServerContext ctx) {
		return List.of(
				spec(searchMotorsTool(), (ex, req) -> safeCall("search_motors", () -> searchMotors(ctx, req))),
				spec(suggestMotorsTool(), (ex, req) -> safeCall("suggest_motors", () -> suggestMotors(ctx, req))),
				spec(assignMotorTool(), (ex, req) -> safeCall("assign_motor", () -> assignMotor(ctx, req)))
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

	private static Tool searchMotorsTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("query", ToolSchemas.stringProp("Optional substring filter on motor designation or manufacturer."));
		props.put("impulse_class", ToolSchemas.enumProp("Optional NAR/TRA impulse class letter (A..O).", IMPULSE_CLASSES));
		props.put("diameter_m", ToolSchemas.numberProp("Optional target motor diameter in meters (for example 0.018 or 0.024).", 0.0, null));
		props.put("diameter_tolerance_m", ToolSchemas.numberProp("Diameter match tolerance in meters (default 0.0005).", 0.0, null));
		props.put("length_max_m", ToolSchemas.numberProp("Optional maximum motor length in meters.", 0.0, null));
		props.put("limit", ToolSchemas.integerProp("Maximum results (1..100, default 30).", 1, MAX_SEARCH_LIMIT));
		return ToolSchemas.readOnlyTool(
				"search_motors",
				"Search Motor Database",
				"Search OpenRocket's thrust-curve motor database using SI dimensions and impulse class.",
				ToolSchemas.objectSchema(props, List.of()));
	}

	private static Tool suggestMotorsTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("mount_component_id", ToolSchemas.stringProp(
				"Optional MotorMount component UUID. Defaults to the first active motor mount."));
		props.put("target_apogee_m", ToolSchemas.numberProp(
				"Optional target apogee in meters (m, > 0). Candidates are ranked by |simulated_apogee - target|.",
				1.0, null));
		props.put("max_results", ToolSchemas.integerProp(
				"Maximum simulated candidates to return (1..8, default 5).",
				1, MotorService.MAX_SUGGEST_RESULTS));
		return ToolSchemas.readOnlyTool(
				"suggest_motors",
				"Suggest and Rank Motors",
				"Deterministically filter fitting motors by physical fit, TWR, and impulse ratio, then simulate "
						+ "the top candidates on a rocket clone (read-only) and return them ranked for assign_motor.",
				ToolSchemas.objectSchema(props, List.of("doc_id")));
	}

	private static Tool assignMotorTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp("MotorMount component UUID from get_design."));
		props.put("motor", ToolSchemas.stringProp("Exact motor designation from suggest_motors or search_motors (for example 'C6-5')."));
		props.put("config_id", ToolSchemas.stringProp("Optional flight configuration id. Defaults to selected configuration."));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"assign_motor",
				"Assign Motor to Mount",
				"Validate physical fit and assign a database motor to a MotorMount (idempotent).",
				ToolSchemas.objectSchema(props, List.of("doc_id", "component_id", "motor")),
				false,
				true);
	}

	private static CallToolResult searchMotors(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String query = ToolArgs.optionalString(args, "query", "Pass query as a substring string.");
		String impulseClass = ToolArgs.optionalString(args, "impulse_class", "Pass impulse_class as A..O.");
		if (impulseClass != null && !IMPULSE_CLASSES.contains(impulseClass.trim().toUpperCase(Locale.ROOT))) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"Invalid impulse_class '" + impulseClass + "'.",
					"Pass impulse_class as one of A..O.",
					Map.of("valid_values", IMPULSE_CLASSES));
		}
		Double diameterM = ToolArgs.optionalDouble(args, "diameter_m", "Pass diameter_m in meters.");
		Double tolObj = ToolArgs.optionalDouble(args, "diameter_tolerance_m", "Pass diameter_tolerance_m in meters.");
		double toleranceM = tolObj != null ? tolObj : MotorService.DEFAULT_DIAMETER_TOLERANCE_M;
		Double lengthMaxM = ToolArgs.optionalDouble(args, "length_max_m", "Pass length_max_m in meters.");
		Integer limitObj = ToolArgs.optionalInt(args, "limit", "Pass limit between 1 and " + MAX_SEARCH_LIMIT + ".");
		int limit = limitObj != null ? limitObj : DEFAULT_SEARCH_LIMIT;
		if (limit < 1 || limit > MAX_SEARCH_LIMIT) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"limit must be between 1 and " + MAX_SEARCH_LIMIT + " (got " + limit + ").",
					"Pass limit between 1 and " + MAX_SEARCH_LIMIT + ".");
		}

		JsonObject result = ctx.motorService().searchMotors(query, impulseClass, diameterM, toleranceM, lengthMaxM, limit);
		Map<String, Object> payload = JsonMaps.toMap(result);
		return ToolResults.ok(
				"Found " + result.get("count").getAsInt() + " matching motor(s).",
				payload);
	}

	private static CallToolResult suggestMotors(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String mountId = ToolArgs.optionalString(args, "mount_component_id",
				"Pass a MotorMount component_id from get_design, or omit for the default mount.");
		Double targetApogeeM = ToolArgs.optionalDouble(args, "target_apogee_m",
				"Pass target_apogee_m as a positive number in meters.");
		if (targetApogeeM != null && targetApogeeM <= 0.0) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"target_apogee_m must be > 0 (got " + targetApogeeM + ").",
					"Pass a positive target_apogee_m in meters.");
		}
		Integer maxObj = ToolArgs.optionalInt(args, "max_results",
				"Pass max_results between 1 and " + MotorService.MAX_SUGGEST_RESULTS + ".");
		int maxResults = maxObj != null ? maxObj : MotorService.DEFAULT_SUGGEST_RESULTS;
		if (maxResults < 1 || maxResults > MotorService.MAX_SUGGEST_RESULTS) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"max_results must be between 1 and " + MotorService.MAX_SUGGEST_RESULTS + ".",
					"Pass max_results between 1 and " + MotorService.MAX_SUGGEST_RESULTS + ".");
		}

		return ctx.documents().read(docId, managed -> {
			JsonObject result;
			try {
				result = ctx.motorService().suggestMotors(managed.document(), mountId, targetApogeeM, maxResults);
			} catch (NotAMountException e) {
				throw new ToolException(
						ErrorCode.NOT_A_MOUNT,
						e.getMessage(),
						"Call get_design(doc_id=\"" + docId + "\") to find a MotorMount (e.g. InnerTube or BodyTube with motorMount=true).");
			} catch (IllegalArgumentException e) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						e.getMessage(),
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.putAll(JsonMaps.toMap(result));
			int count = result.getAsJsonArray("candidates").size();
			return ToolResults.ok(
					"Suggested " + count + " motor candidate(s) for " + managed.id() + ".",
					payload);
		});
	}

	private static CallToolResult assignMotor(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.requireString(args, "component_id", "Pass MotorMount component_id from get_design.");
		String motor = ToolArgs.requireString(args, "motor",
				"Pass a motor designation from suggest_motors or search_motors.");
		String configId = ToolArgs.optionalString(args, "config_id",
				"Pass config_id or omit for the selected flight configuration.");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");

		return ctx.documents().mutate(docId, expectedRevision, "assign_motor", true, managed -> {
			if (ctx.designService().findById(managed.document().getRocket(), componentId) == null) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			AssignResult res;
			try {
				res = ctx.motorService().assignMotor(managed.document().getRocket(), componentId, motor, configId);
			} catch (NotAMountException e) {
				throw new ToolException(
						ErrorCode.NOT_A_MOUNT,
						e.getMessage(),
						"Pass the component_id of a MotorMount (e.g. InnerTube) from get_design.");
			} catch (MotorNotFoundException e) {
				throw new ToolException(
						ErrorCode.MOTOR_NOT_FOUND,
						e.getMessage(),
						"Call search_motors(query=\"" + motor + "\") to find a valid motor designation.",
						Map.of("nearest", e.nearest()));
			} catch (MotorDoesNotFitException e) {
				throw new ToolException(
						ErrorCode.MOTOR_DOES_NOT_FIT,
						e.getMessage(),
						String.format(Locale.ROOT,
								"Call search_motors(diameter_m=%.4f, length_max_m=%.4f) or suggest_motors(doc_id=\"%s\").",
								e.mountDiameterM(), e.mountLengthM(), docId),
						Map.of("mount_diameter_m", e.mountDiameterM(), "mount_length_m", e.mountLengthM()));
			}

			long resultRevision = res.changed() ? managed.revision() + 1 : managed.revision();
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", resultRevision);
			payload.put("component_id", res.mountId());
			payload.put("motor", res.designation());
			payload.put("config_id", res.configId());
			payload.put("status", res.changed() ? "assigned" : "already_assigned");
			String summary = (res.changed() ? "Assigned motor " : "Motor already assigned: ")
					+ res.designation() + " on " + res.mountId() + " (revision=" + resultRevision + ").";
			return res.changed()
					? MutationOutcome.changed(ToolResults.ok(summary, payload))
					: MutationOutcome.unchanged(ToolResults.ok(summary, payload));
		});
	}
}
