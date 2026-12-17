package info.openrocket.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import info.openrocket.core.startup.OpenRocketCore;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Implementation;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;

class McpStdioIntegrationTest {

	@TempDir
	Path tempDir;

	@Test
	@SuppressWarnings("unchecked")
	void endToEndStdioLifecycleAndSimulation() throws Exception {
		Path exampleOrk = tempDir.resolve("simple.ork");
		try (InputStream in = OpenRocketCore.class.getResourceAsStream(
				"/datafiles/examples/A simple model rocket.ork")) {
			assertNotNull(in, "Example .ork resource must exist in core");
			Files.copy(in, exampleOrk);
		}

		StdioClientTransport transport = createSpawnedServerTransport(tempDir);
		try (McpSyncClient client = McpClient.sync(transport)
				.clientInfo(new Implementation("mcp-integration-test", "1.0.0"))
				.initializationTimeout(Duration.ofSeconds(60))
				.requestTimeout(Duration.ofSeconds(60))
				.build()) {

			InitializeResult init = client.initialize();
			assertEquals(McpServerFactory.SERVER_NAME, init.serverInfo().name());
			assertNotNull(init.instructions());
			assertTrue(init.instructions().contains("engineering estimates"));

			ListToolsResult toolsResult = client.listTools();
			assertEquals(20, toolsResult.tools().size(),
					"Expected exact 20-tool surface, got " + toolsResult.tools().size());
			assertFalse(client.listResources().resources().isEmpty());
			assertFalse(client.listResourceTemplates().resourceTemplates().isEmpty());
			assertEquals(2, client.listPrompts().prompts().size());
			for (Tool tool : toolsResult.tools()) {
				assertNotNull(tool.annotations(), "Missing annotations on " + tool.name());
				assertEquals(Boolean.FALSE, tool.annotations().openWorldHint(),
						"openWorldHint must be false on " + tool.name());
			}

			// 1. new_document -> get_design -> save_document
			CallToolResult created = client.callTool(call("new_document",
					Map.of("template", "basic", "payload_mass_kg", 0.1)));
			assertFalse(Boolean.TRUE.equals(created.isError()), firstText(created));
			Map<String, Object> createdMap = (Map<String, Object>) created.structuredContent();
			String doc1 = (String) createdMap.get("doc_id");
			assertEquals("doc-1", doc1);
			assertEquals(0, ((Number) createdMap.get("revision")).intValue());

			CallToolResult design = client.callTool(call("get_design", Map.of("doc_id", doc1)));
			assertFalse(Boolean.TRUE.equals(design.isError()), firstText(design));
			Map<String, Object> designMap = (Map<String, Object>) design.structuredContent();
			Map<String, Object> totals = (Map<String, Object>) designMap.get("totals");
			assertNotNull(totals, "designMap=" + designMap);
			assertNotNull(totals.get("mass_kg"), "designMap=" + designMap);
			assertTrue(((Number) totals.get("mass_kg")).doubleValue() > 0.1);

			CallToolResult saved = client.callTool(call("save_document",
					Map.of("doc_id", doc1, "path", "saved-basic")));
			assertFalse(Boolean.TRUE.equals(saved.isError()), firstText(saved));
			Map<String, Object> savedMap = (Map<String, Object>) saved.structuredContent();
			assertTrue(((String) savedMap.get("path")).endsWith("saved-basic.ork"));
			assertEquals(0, ((Number) savedMap.get("revision")).intValue());

			// Outside allowed root must fail with PATH_NOT_ALLOWED.
			Path outsidePath = tempDir.getParent().resolve("forbidden-outside.ork");
			CallToolResult denied = client.callTool(call("save_document",
					Map.of("doc_id", doc1, "path", outsidePath.toString())));
			assertTrue(Boolean.TRUE.equals(denied.isError()));
			assertTrue(firstText(denied).contains("PATH_NOT_ALLOWED"), firstText(denied));

			// 2. open_document -> list_simulations -> run_simulation -> close_document
			CallToolResult opened = client.callTool(call("open_document",
					Map.of("path", "simple.ork")));
			assertFalse(Boolean.TRUE.equals(opened.isError()), firstText(opened));
			Map<String, Object> openedMap = (Map<String, Object>) opened.structuredContent();
			String doc2 = (String) openedMap.get("doc_id");
			assertTrue(((Number) openedMap.get("component_count")).intValue() > 3);

			CallToolResult sims = client.callTool(call("list_simulations", Map.of("doc_id", doc2)));
			assertFalse(Boolean.TRUE.equals(sims.isError()), firstText(sims));

			CallToolResult simResult = client.callTool(call("run_simulation", Map.of("doc_id", doc2)));
			assertFalse(Boolean.TRUE.equals(simResult.isError()), firstText(simResult));
			Map<String, Object> simMap = (Map<String, Object>) simResult.structuredContent();
			assertEquals(1, ((Number) simMap.get("revision")).intValue());
			double apogeeM = ((Number) simMap.get("apogee_m")).doubleValue();
			assertTrue(apogeeM > 10.0, "Expected positive apogee_m, got " + apogeeM);
			assertTrue(String.valueOf(simMap.get("disclaimer")).contains("engineering estimates"));

			// Unsaved state after run_simulation requires discard=true.
			CallToolResult closeBlocked = client.callTool(call("close_document",
					Map.of("doc_id", doc2)));
			assertTrue(Boolean.TRUE.equals(closeBlocked.isError()));
			assertTrue(firstText(closeBlocked).contains("UNSAVED_CHANGES"), firstText(closeBlocked));

			CallToolResult closed = client.callTool(call("close_document",
					Map.of("doc_id", doc2, "discard", true)));
			assertFalse(Boolean.TRUE.equals(closed.isError()), firstText(closed));
		}
	}

	static StdioClientTransport createSpawnedServerTransport(Path allowedRoot) throws Exception {
		String cpFileProp = System.getProperty("llamarocket.mcp.spawnClasspathFile");
		String classpath;
		if (cpFileProp != null && Files.exists(Path.of(cpFileProp))) {
			classpath = Files.readString(Path.of(cpFileProp), StandardCharsets.UTF_8).trim();
		} else {
			classpath = System.getProperty("java.class.path");
		}

		Path argFile = allowedRoot.resolve("mcp-server-jvm.args");
		String escapedCp = "\"" + classpath.replace("\\", "\\\\") + "\"";
		String argsContent = "-Djava.awt.headless=true\n"
				+ "-cp " + escapedCp + "\n"
				+ "info.openrocket.mcp.McpMain\n"
				+ "--allowed-root\n"
				+ "\"" + allowedRoot.toAbsolutePath().toString().replace("\\", "\\\\") + "\"\n";
		Files.writeString(argFile, argsContent, StandardCharsets.UTF_8);

		String javaBin = Path.of(System.getProperty("java.home"), "bin",
				System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java")
				.toString();

		ServerParameters params = ServerParameters.builder(javaBin)
				.arg("@" + argFile.toAbsolutePath())
				.build();
		return new StdioClientTransport(params, McpJsonDefaults.getMapper());
	}

	private static CallToolRequest call(String name, Map<String, Object> args) {
		return CallToolRequest.builder().name(name).arguments(args).build();
	}

	private static String firstText(CallToolResult result) {
		if (result == null || result.content() == null || result.content().isEmpty()) {
			return "<empty>";
		}
		Object first = result.content().get(0);
		if (first instanceof TextContent text) {
			return text.text();
		}
		return String.valueOf(first);
	}
}
