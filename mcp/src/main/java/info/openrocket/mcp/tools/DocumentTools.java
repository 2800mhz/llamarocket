package info.openrocket.mcp.tools;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonObject;

import info.openrocket.core.ai.tools.DocumentService;
import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.file.RocketLoadException;
import info.openrocket.mcp.DocumentStore.ManagedDocument;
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
 * Document lifecycle tools ({@code new_document}, {@code open_document},
 * {@code save_document}, {@code close_document}) plus {@code get_design}.
 */
public final class DocumentTools {

	private static final int DEFAULT_DESIGN_DEPTH = 6;
	private static final int MAX_DESIGN_DEPTH = 12;

	private DocumentTools() {
	}

	public static List<SyncToolSpecification> specifications(ServerContext ctx) {
		return List.of(
				spec(newDocumentTool(), (ex, req) -> safeCall("new_document", () -> newDocument(ctx, req))),
				spec(openDocumentTool(), (ex, req) -> safeCall("open_document", () -> openDocument(ctx, req))),
				spec(saveDocumentTool(), (ex, req) -> safeCall("save_document", () -> saveDocument(ctx, req))),
				spec(closeDocumentTool(), (ex, req) -> safeCall("close_document", () -> closeDocument(ctx, req))),
				spec(getDesignTool(), (ex, req) -> safeCall("get_design", () -> getDesign(ctx, req)))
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

	private static Tool newDocumentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("template", ToolSchemas.enumProp(
				"Starting rocket template: 'basic' creates a complete single-stage rocket with nose cone, "
						+ "body tube, motor mount, fins, parachute, and optional payload; 'empty' creates a bare rocket.",
				List.of("basic", "empty")));
		props.put("payload_mass_kg", ToolSchemas.numberProp(
				"Optional payload mass in kilograms (kg, >= 0) added when template='basic'. Default 0.",
				0.0, null));
		return ToolSchemas.mutatingTool(
				"new_document",
				"Create New Rocket Document",
				"Create a new in-memory rocket document from the 'basic' single-stage blueprint or 'empty' template. "
						+ "All units are SI (meters, kilograms). Returns doc_id, revision=0, and a compact design summary.",
				ToolSchemas.objectSchema(props, List.of()),
				false,
				false);
	}

	private static Tool openDocumentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("path", ToolSchemas.stringProp(
				"Path to a local .ork, .rkt, or .CDX1 rocket file inside one of the server's allowed roots."));
		return ToolSchemas.mutatingTool(
				"open_document",
				"Open Rocket Document",
				"Open a local OpenRocket (.ork), RockSim (.rkt), or RASAero (.CDX1) file inside an allowed root "
						+ "and register it in the session store. Returns doc_id, revision=0, component count, and load warnings.",
				ToolSchemas.objectSchema(props, List.of("path")),
				false,
				false);
	}

	private static Tool saveDocumentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("path", ToolSchemas.stringProp(
				"Optional target file path inside an allowed root. Appends '.ork' when no extension is present. "
						+ "Defaults to the path the document was opened from or previously saved to."));
		return ToolSchemas.mutatingTool(
				"save_document",
				"Save Rocket Document",
				"Save an open document to disk in OpenRocket (.ork) format inside an allowed root. "
						+ "Saving clears dirty state and does not increment the design revision.",
				ToolSchemas.objectSchema(props, List.of("doc_id")),
				false,
				true);
	}

	private static Tool closeDocumentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id to close."));
		props.put("discard", ToolSchemas.booleanProp(
				"Set true to close a document that has unsaved design changes; defaults to false."));
		return ToolSchemas.mutatingTool(
				"close_document",
				"Close Rocket Document",
				"Close an open document in the session store. Fails with UNSAVED_CHANGES if the document has "
						+ "unsaved edits unless discard=true.",
				ToolSchemas.objectSchema(props, List.of("doc_id")),
				false,
				false);
	}

	private static Tool getDesignTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp(
				"Optional component ID to use as subtree root instead of the full rocket."));
		props.put("depth", ToolSchemas.integerProp(
				"Maximum component-tree depth to include (1..12, default 6).",
				1, MAX_DESIGN_DEPTH));
		return ToolSchemas.readOnlyTool(
				"get_design",
				"Get Rocket Design Summary",
				"Read the rocket component tree, launch mass/CG (kg, m), headless Barrowman or simulated stability "
						+ "(calibers, CG/CP in meters), assigned motors, and simulations. All units are SI. "
						+ "Use component IDs from this tree when calling get_component or set_properties.",
				ToolSchemas.objectSchema(props, List.of("doc_id")));
	}

	private static CallToolResult newDocument(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String template = ToolArgs.optionalString(args, "template",
				"Pass template='basic' or template='empty'.");
		if (template == null || template.isBlank()) {
			template = "basic";
		}
		String normalizedTemplate = template.toLowerCase(Locale.ROOT);
		if (!"basic".equals(normalizedTemplate) && !"empty".equals(normalizedTemplate)) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"Invalid template '" + template + "'; valid values are 'basic' and 'empty'.",
					"Call new_document with template='basic' or template='empty'.",
					Map.of("valid_values", List.of("basic", "empty")));
		}
		Double payloadObj = ToolArgs.optionalDouble(args, "payload_mass_kg",
				"Pass payload_mass_kg as a non-negative number in kilograms (for example 0.25).");
		double payloadMassKg = payloadObj != null ? payloadObj : 0.0;
		if (payloadMassKg < 0.0) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"payload_mass_kg must be >= 0 (got " + payloadMassKg + ").",
					"Pass a non-negative payload_mass_kg in kilograms.");
		}

		OpenRocketDocument document = ctx.documentService().create(normalizedTemplate, payloadMassKg);
		ManagedDocument managed = ctx.documents().register(document, null);
		JsonObject summaryJson = ctx.documentService().summarize(document, DEFAULT_DESIGN_DEPTH);

		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("doc_id", managed.id());
		payload.put("revision", managed.revision());
		payload.put("template", normalizedTemplate);
		payload.putAll(JsonMaps.toMap(summaryJson));

		int count = DocumentService.componentCount(document);
		return ToolResults.ok(
				"Created document " + managed.id() + " (template=" + normalizedTemplate
						+ ", components=" + count + ", revision=0).",
				payload);
	}

	private static CallToolResult openDocument(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String rawPath = ToolArgs.requireString(args, "path",
				"Pass path='<file.ork>' inside an allowed root.");
		Path resolved = ctx.config().resolveOpenPath(rawPath);

		DocumentService.Loaded loaded;
		try {
			loaded = ctx.documentService().open(resolved.toFile());
		} catch (RocketLoadException e) {
			throw new ToolException(
					ErrorCode.BAD_ARGUMENT,
					"Failed to load rocket file '" + resolved.getFileName() + "': " + e.getMessage(),
					"Verify that the file is a valid OpenRocket (.ork), RockSim (.rkt), or RASAero (.CDX1) file.");
		}

		ManagedDocument managed = ctx.documents().register(loaded.document(), resolved);
		int count = DocumentService.componentCount(loaded.document());
		Path fileNamePath = resolved.getFileName();
		String fileName = fileNamePath != null ? fileNamePath.toString() : resolved.toString();

		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("doc_id", managed.id());
		payload.put("revision", managed.revision());
		payload.put("path", resolved.toString());
		payload.put("file_name", fileName);
		payload.put("name", loaded.document().getRocket().getName());
		payload.put("component_count", count);
		payload.put("warnings", loaded.warnings());

		return ToolResults.ok(
				"Opened '" + fileName + "' as " + managed.id() + " (" + count + " components, revision=0).",
				payload);
	}

	private static CallToolResult saveDocument(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id from new_document or open_document.");
		String rawPath = ToolArgs.optionalString(args, "path",
				"Pass path='<file.ork>' inside an allowed root.");

		return ctx.documents().read(docId, managed -> {
			Path targetPath;
			if (rawPath != null && !rawPath.isBlank()) {
				targetPath = ctx.config().resolveSavePath(rawPath);
			} else if (managed.path() != null) {
				targetPath = ctx.config().resolveSavePath(managed.path().toString());
			} else {
				throw new ToolException(
						ErrorCode.BAD_ARGUMENT,
						"Document " + docId + " has no associated file path yet.",
						"Call save_document(doc_id=\"" + docId + "\", path=\"my-rocket.ork\") with a path inside an allowed root.");
			}

			DocumentService.Saved saved;
			try {
				Path parent = targetPath.getParent();
				if (parent != null) {
					java.nio.file.Files.createDirectories(parent);
				}
				saved = ctx.documentService().save(managed.document(), targetPath.toFile());
			} catch (IOException e) {
				throw new ToolException(
						ErrorCode.BAD_ARGUMENT,
						"Failed to save document to '" + targetPath + "': " + e.getMessage(),
						"Check write permissions and pass a valid writable path inside an allowed root.");
			}

			managed.setPath(saved.path());
			managed.setDirty(false);

			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.put("path", saved.path().toString());
			payload.put("bytes_written", saved.bytes());
			payload.put("warnings", saved.warnings());

			return ToolResults.ok(
					"Saved " + managed.id() + " to '" + saved.path() + "' (" + saved.bytes()
							+ " bytes, revision=" + managed.revision() + ").",
					payload);
		});
	}

	private static CallToolResult closeDocument(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id of an open document.");
		Boolean discardObj = ToolArgs.optionalBoolean(args, "discard",
				"Pass discard=true or discard=false.");
		boolean discard = discardObj != null && discardObj;

		ctx.documents().close(docId, discard);

		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("doc_id", docId);
		payload.put("closed", true);
		return ToolResults.ok("Closed document " + docId + ".", payload);
	}

	private static CallToolResult getDesign(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id",
				"Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.optionalString(args, "component_id",
				"Pass a component_id string from get_design, or omit component_id for the full rocket.");
		Integer depthObj = ToolArgs.optionalInt(args, "depth",
				"Pass depth as an integer between 1 and " + MAX_DESIGN_DEPTH + ".");
		int depth = depthObj != null ? depthObj : DEFAULT_DESIGN_DEPTH;
		if (depth < 1 || depth > MAX_DESIGN_DEPTH) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"depth must be between 1 and " + MAX_DESIGN_DEPTH + " (got " + depth + ").",
					"Call get_design with depth between 1 and " + MAX_DESIGN_DEPTH + ".");
		}

		return ctx.documents().read(docId, managed -> {
			JsonObject summary;
			try {
				summary = ctx.designService().designSummary(managed.document(), componentId, depth);
			} catch (IllegalArgumentException e) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") without component_id to inspect valid component IDs.");
			}

			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.putAll(JsonMaps.toMap(summary));

			String stabilitySummary = "n/a";
			if (summary.has("stability") && summary.get("stability").isJsonObject()) {
				JsonObject stab = summary.getAsJsonObject("stability");
				if (stab.has("calibers")) {
					stabilitySummary = String.format(Locale.ROOT, "%.2f cal", stab.get("calibers").getAsDouble());
				}
			}
			return ToolResults.ok(
					"Design " + managed.id() + " (revision=" + managed.revision()
							+ ", name='" + managed.document().getRocket().getName()
							+ "', stability=" + stabilitySummary + ").",
					payload);
		});
	}
}
