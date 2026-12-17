package info.openrocket.mcp;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.spec.McpSchema.GetPromptResult;
import io.modelcontextprotocol.spec.McpSchema.Prompt;
import io.modelcontextprotocol.spec.McpSchema.PromptArgument;
import io.modelcontextprotocol.spec.McpSchema.PromptMessage;
import io.modelcontextprotocol.spec.McpSchema.Role;
import io.modelcontextprotocol.spec.McpSchema.TextContent;

/**
 * Guided MCP workflow prompts for designing to a target apogee and analyzing
 * an existing rocket design.
 */
public final class McpPrompts {

	private McpPrompts() {
	}

	public static List<SyncPromptSpecification> specifications() {
		Prompt designPrompt = new Prompt(
				"design-for-apogee",
				"Design Rocket for Target Apogee",
				"End-to-end workflow to design a stable rocket and hit a target apogee using SI units.",
				List.of(
						new PromptArgument("target_apogee_m", "Target apogee in meters (SI).", true),
						new PromptArgument("payload_mass_kg", "Optional payload mass in kilograms (SI).", false)
				));

		SyncPromptSpecification designSpec = new SyncPromptSpecification(
				designPrompt,
				(ex, req) -> {
					Map<String, Object> args = req.arguments() != null ? req.arguments() : Map.of();
					String target = String.valueOf(args.getOrDefault("target_apogee_m", "300"));
					Object payload = args.get("payload_mass_kg");
					String payloadNote = payload != null
							? " with payload_mass_kg=" + payload
							: "";
					String text = "Design a single-stage rocket to reach target_apogee_m=" + target + " m" + payloadNote + ".\n"
							+ "1. Call new_document(template='basic'" + (payload != null ? ", payload_mass_kg=" + payload : "") + ").\n"
							+ "2. Inspect the design via get_design and verify stability calibers (target 1.5..2.5 calibers).\n"
							+ "   Adjust fin size or airframe length via get_component + set_properties if needed.\n"
							+ "3. Call suggest_motors(doc_id, target_apogee_m=" + target + ") to rank fitting motors.\n"
							+ "4. Call assign_motor with the best candidate designation from suggest_motors (never guess motor IDs).\n"
							+ "5. Call run_simulation(doc_id) and adjust once if apogee or stability is off-target (avoid oscillating).\n"
							+ "6. Report the final design, motor, simulated apogee, and stability, noting that simulation results are engineering estimates.";
					return new GetPromptResult(
							"Workflow to design a rocket for " + target + " m apogee",
							List.of(new PromptMessage(Role.USER, new TextContent(text))));
				});

		Prompt analyzePrompt = new Prompt(
				"analyze-design",
				"Analyze Existing Rocket Design",
				"Read-only engineering review of an open rocket document.",
				List.of(new PromptArgument("doc_id", "Open document id from open_document or new_document.", true)));

		SyncPromptSpecification analyzeSpec = new SyncPromptSpecification(
				analyzePrompt,
				(ex, req) -> {
					Map<String, Object> args = req.arguments() != null ? req.arguments() : Map.of();
					String docId = String.valueOf(args.getOrDefault("doc_id", "doc-1"));
					String text = "Perform a read-only engineering analysis of document " + docId + " in the user's language.\n"
							+ "1. Call get_design(doc_id='" + docId + "') to inspect the component tree, mass, CG, stability, and motors.\n"
							+ "2. Call get_component on key components (nose cone, airframe, fins, motor mount, parachute) as needed.\n"
							+ "3. Call list_simulations and get_simulation_results if simulations have been run.\n"
							+ "4. Summarize geometry, mass budget, static/simulated stability, recovery readiness, and any warnings. Do not mutate the document.";
					return new GetPromptResult(
							"Read-only engineering analysis for " + docId,
							List.of(new PromptMessage(Role.USER, new TextContent(text))));
				});

		return List.of(designSpec, analyzeSpec);
	}
}
