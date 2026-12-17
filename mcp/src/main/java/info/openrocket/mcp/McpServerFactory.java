package info.openrocket.mcp;

import java.util.ArrayList;
import java.util.List;

import info.openrocket.core.util.BuildProperties;
import info.openrocket.mcp.tools.DesignTools;
import info.openrocket.mcp.tools.DocumentTools;
import info.openrocket.mcp.tools.MotorTools;
import info.openrocket.mcp.tools.SimulationTools;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceTemplateSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpServerTransportProvider;

/**
 * Wires tools, resources, and prompts into an {@link McpSyncServer}.
 */
public final class McpServerFactory {

	public static final String SERVER_NAME = "llamarocket-mcp";

	private static final String INSTRUCTIONS =
			"LlamaRocket MCP server for OpenRocket rocket design and 6-DOF flight simulation. "
					+ "All lengths, masses, velocities, pressures, and temperatures use SI units "
					+ "(meters, kilograms, m/s, pascals, kelvin). Always inspect component IDs via "
					+ "new_document or get_design before editing; never guess component or motor IDs. "
					+ "Simulation results are engineering estimates, not a prediction of actual flight performance.";

	private McpServerFactory() {
	}

	public static List<SyncToolSpecification> toolSpecifications(ServerContext context) {
		List<SyncToolSpecification> specs = new ArrayList<>();
		specs.addAll(DocumentTools.specifications(context));
		specs.addAll(DesignTools.specifications(context));
		specs.addAll(MotorTools.specifications(context));
		specs.addAll(SimulationTools.specifications(context));
		return specs;
	}

	public static McpSyncServer build(McpServerTransportProvider transportProvider, ServerContext context) {
		String version = resolveVersion();
		ServerCapabilities capabilities = ServerCapabilities.builder()
				.tools(false)
				.resources(false, false)
				.prompts(false)
				.build();

		McpSyncServer server = McpServer.sync(transportProvider)
				.serverInfo(SERVER_NAME, version)
				.instructions(INSTRUCTIONS)
				.capabilities(capabilities)
				.build();

		for (SyncToolSpecification tool : toolSpecifications(context)) {
			server.addTool(tool);
		}
		for (SyncResourceSpecification resource : McpResources.resourceSpecifications(context)) {
			server.addResource(resource);
		}
		for (SyncResourceTemplateSpecification template : McpResources.resourceTemplateSpecifications(context)) {
			server.addResourceTemplate(template);
		}
		for (SyncPromptSpecification prompt : McpPrompts.specifications()) {
			server.addPrompt(prompt);
		}
		return server;
	}

	private static String resolveVersion() {
		try {
			String version = BuildProperties.getVersion();
			if (version != null && !version.isBlank()) {
				return version;
			}
		} catch (Throwable ignored) {
			// Fall back to default version string if build.properties is unavailable.
		}
		return "0.1.0";
	}
}
