package info.openrocket.mcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import info.openrocket.core.ai.tools.DesignService.AppliedProperty;
import info.openrocket.core.ai.tools.DesignService.PropertyChange;
import info.openrocket.core.rocketcomponent.RocketComponent;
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
 * Component inspection, tree editing, property, and material tools.
 */
public final class DesignTools {

	private static final int DEFAULT_MATERIAL_LIMIT = 50;
	private static final int MAX_MATERIAL_LIMIT = 200;

	private DesignTools() {
	}

	public static List<SyncToolSpecification> specifications(ServerContext ctx) {
		return List.of(
				spec(getComponentTool(), (ex, req) -> safeCall("get_component", () -> getComponent(ctx, req))),
				spec(listComponentTypesTool(), (ex, req) -> safeCall("list_component_types", () -> listComponentTypes(ctx, req))),
				spec(listMaterialsTool(), (ex, req) -> safeCall("list_materials", () -> listMaterials(ctx, req))),
				spec(addComponentTool(), (ex, req) -> safeCall("add_component", () -> addComponent(ctx, req))),
				spec(deleteComponentTool(), (ex, req) -> safeCall("delete_component", () -> deleteComponent(ctx, req))),
				spec(moveComponentTool(), (ex, req) -> safeCall("move_component", () -> moveComponent(ctx, req))),
				spec(setPropertiesTool(), (ex, req) -> safeCall("set_properties", () -> setProperties(ctx, req))),
				spec(setMaterialTool(), (ex, req) -> safeCall("set_material", () -> setMaterial(ctx, req)))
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

	private static Tool getComponentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp("Component UUID from get_design."));
		return ToolSchemas.readOnlyTool(
				"get_component",
				"Get Component Properties",
				"Read all live properties (with SI units, types, editability, and enum choices), material, "
						+ "and assigned motor for a single component. Always call before set_properties.",
				ToolSchemas.objectSchema(props, List.of("doc_id", "component_id")));
	}

	private static Tool listComponentTypesTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("parent_id", ToolSchemas.stringProp(
				"Optional parent component UUID. Defaults to the rocket root."));
		return ToolSchemas.readOnlyTool(
				"list_component_types",
				"List Compatible Component Types",
				"List concrete OpenRocket component types that are compatible as children of parent_id.",
				ToolSchemas.objectSchema(props, List.of("doc_id")));
	}

	private static Tool listMaterialsTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("category", ToolSchemas.enumProp(
				"Material category: BULK (kg/m^3), SURFACE (kg/m^2), or LINE (kg/m).",
				List.of("BULK", "SURFACE", "LINE")));
		props.put("query", ToolSchemas.stringProp(
				"Optional case-insensitive substring filter on material name or group."));
		props.put("limit", ToolSchemas.integerProp(
				"Maximum number of materials to return (1..200, default 50).",
				1, MAX_MATERIAL_LIMIT));
		return ToolSchemas.readOnlyTool(
				"list_materials",
				"List Materials",
				"Search OpenRocket's material database by category (BULK, SURFACE, LINE) and optional substring query.",
				ToolSchemas.objectSchema(props, List.of("category")));
	}

	private static Tool addComponentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("parent_id", ToolSchemas.stringProp("Parent component UUID from get_design."));
		props.put("type", ToolSchemas.stringProp(
				"Concrete OpenRocket component class name (for example BodyTube, NoseCone, TrapezoidFinSet). "
						+ "Use list_component_types to inspect valid types for the parent."));
		props.put("name", ToolSchemas.stringProp("Optional display name for the new component."));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"add_component",
				"Add Component",
				"Instantiate and attach a compatible child component to parent_id. Returns the new component_id.",
				ToolSchemas.objectSchema(props, List.of("doc_id", "parent_id", "type")),
				false,
				false);
	}

	private static Tool deleteComponentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp("Component UUID to remove (cannot be Rocket or AxialStage)."));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"delete_component",
				"Delete Component",
				"Remove a non-stage component and its subtree from the rocket.",
				ToolSchemas.objectSchema(props, List.of("doc_id", "component_id")),
				true,
				false);
	}

	private static Tool moveComponentTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp("Component UUID to move (cannot be Rocket or AxialStage)."));
		props.put("new_parent_id", ToolSchemas.stringProp(
				"Optional target parent UUID. Defaults to the component's current parent."));
		props.put("index", ToolSchemas.integerProp(
				"0-based child index in the target parent (clamped to child count).",
				0, null));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"move_component",
				"Move Component",
				"Reorder a component within its parent or reparent it to a compatible parent at the given index.",
				ToolSchemas.objectSchema(props, List.of("doc_id", "component_id", "index")),
				false,
				false);
	}

	private static Tool setPropertiesTool() {
		Map<String, Object> changeProps = new LinkedHashMap<>();
		changeProps.put("name", ToolSchemas.stringProp("Editable property name from get_component."));
		Map<String, Object> anyValue = new LinkedHashMap<>();
		anyValue.put("description", "New property value in SI units (number, boolean, or enum/string).");
		changeProps.put("value", anyValue);
		Map<String, Object> changeSchema = ToolSchemas.objectSchema(changeProps, List.of("name", "value"));

		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp("Component UUID from get_design."));
		props.put("changes", ToolSchemas.arrayProp(
				"Non-empty list of {name, value} property updates applied transactionally (all-or-nothing).",
				changeSchema));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"set_properties",
				"Set Component Properties",
				"Transactionally update one or more editable properties on a component in SI units. "
						+ "If any change fails, all prior changes in the batch are rolled back. "
						+ "Returns the live value_after re-read from the component for each change.",
				ToolSchemas.objectSchema(props, List.of("doc_id", "component_id", "changes")),
				false,
				true);
	}

	private static Tool setMaterialTool() {
		Map<String, Object> props = new LinkedHashMap<>();
		props.put("doc_id", ToolSchemas.stringProp("Document id returned by new_document or open_document."));
		props.put("component_id", ToolSchemas.stringProp("Component UUID from get_design."));
		props.put("target", ToolSchemas.enumProp(
				"Material category: bulk, surface, or line.",
				List.of("bulk", "surface", "line")));
		props.put("material", ToolSchemas.stringProp(
				"Exact material name from list_materials (for example 'Cardboard' or 'Balsa')."));
		props.put("expected_revision", ToolSchemas.expectedRevisionProp());
		return ToolSchemas.mutatingTool(
				"set_material",
				"Set Component Material",
				"Assign an OpenRocket database material to a component (idempotent).",
				ToolSchemas.objectSchema(props, List.of("doc_id", "component_id", "target", "material")),
				false,
				true);
	}

	private static CallToolResult getComponent(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.requireString(args, "component_id", "Pass component_id from get_design.");

		return ctx.documents().read(docId, managed -> {
			JsonObject info;
			try {
				info = ctx.designService().inspectSingleComponent(managed.document().getRocket(), componentId);
			} catch (IllegalArgumentException e) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.putAll(JsonMaps.toMap(info));
			return ToolResults.ok(
					"Component " + info.get("name").getAsString() + " (" + info.get("type").getAsString() + ").",
					payload);
		});
	}

	private static CallToolResult listComponentTypes(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String parentId = ToolArgs.optionalString(args, "parent_id",
				"Pass parent_id from get_design, or omit for the rocket root.");

		return ctx.documents().read(docId, managed -> {
			JsonObject types;
			try {
				types = ctx.designService().listComponentTypes(managed.document().getRocket(), parentId);
			} catch (IllegalArgumentException e) {
				throw new ToolException(
						ErrorCode.PARENT_NOT_FOUND,
						"Parent component '" + parentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", managed.revision());
			payload.putAll(JsonMaps.toMap(types));
			int count = types.getAsJsonArray("allowed").size();
			return ToolResults.ok(
					"Found " + count + " compatible component type(s) for "
							+ types.getAsJsonObject("parent").get("type").getAsString() + ".",
					payload);
		});
	}

	private static CallToolResult listMaterials(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String category = ToolArgs.requireString(args, "category",
				"Pass category as BULK, SURFACE, or LINE.");
		String query = ToolArgs.optionalString(args, "query",
				"Pass query as a substring filter string, or omit it.");
		Integer limitObj = ToolArgs.optionalInt(args, "limit",
				"Pass limit as an integer between 1 and " + MAX_MATERIAL_LIMIT + ".");
		int limit = limitObj != null ? limitObj : DEFAULT_MATERIAL_LIMIT;
		if (limit < 1 || limit > MAX_MATERIAL_LIMIT) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"limit must be between 1 and " + MAX_MATERIAL_LIMIT + " (got " + limit + ").",
					"Call list_materials with limit between 1 and " + MAX_MATERIAL_LIMIT + ".");
		}

		String normalizedCategory = category.trim().toUpperCase(Locale.ROOT);
		JsonArray materials;
		try {
			materials = ctx.designService().listMaterials(normalizedCategory, query, limit);
		} catch (IllegalArgumentException e) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"Invalid material category '" + category + "'.",
					"Pass category='BULK', 'SURFACE', or 'LINE'.",
					Map.of("valid_values", List.of("BULK", "SURFACE", "LINE")));
		}

		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("category", normalizedCategory);
		payload.put("count", materials.size());
		payload.put("materials", JsonMaps.toList(materials));
		return ToolResults.ok(
				"Listed " + materials.size() + " " + normalizedCategory + " material(s).",
				payload);
	}

	private static CallToolResult addComponent(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String parentId = ToolArgs.requireString(args, "parent_id", "Pass parent_id from get_design.");
		String type = ToolArgs.requireString(args, "type",
				"Pass a valid component type from list_component_types.");
		String name = ToolArgs.optionalString(args, "name", "Pass an optional component name string.");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");

		return ctx.documents().mutate(docId, expectedRevision, "add_component", true, managed -> {
			if (ctx.designService().findById(managed.document().getRocket(), parentId) == null) {
				throw new ToolException(
						ErrorCode.PARENT_NOT_FOUND,
						"Parent component '" + parentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			RocketComponent added;
			try {
				added = ctx.designService().addComponent(managed.document().getRocket(), parentId, type, name);
			} catch (ClassNotFoundException e) {
				JsonObject allowed = ctx.designService().listComponentTypes(managed.document().getRocket(), parentId);
				throw new ToolException(
						ErrorCode.INVALID_VALUE,
						"Unknown component type '" + type + "'.",
						"Call list_component_types(doc_id=\"" + docId + "\", parent_id=\"" + parentId + "\") for valid types.",
						Map.of("allowed", JsonMaps.toList(allowed.getAsJsonArray("allowed"))));
			} catch (IllegalArgumentException e) {
				JsonObject allowed = ctx.designService().listComponentTypes(managed.document().getRocket(), parentId);
				throw new ToolException(
						ErrorCode.INCOMPATIBLE_PARENT,
						e.getMessage(),
						"Call list_component_types(doc_id=\"" + docId + "\", parent_id=\"" + parentId + "\") for compatible types.",
						Map.of("allowed", JsonMaps.toList(allowed.getAsJsonArray("allowed"))));
			} catch (Exception e) {
				throw new ToolException(
						ErrorCode.INVALID_VALUE,
						"Failed to add component '" + type + "': " + e.getMessage(),
						"Call list_component_types(doc_id=\"" + docId + "\", parent_id=\"" + parentId + "\").");
			}

			long nextRevision = managed.revision() + 1;
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", nextRevision);
			payload.put("component_id", added.getID().toString());
			payload.put("parent_id", parentId);
			payload.put("type", added.getClass().getSimpleName());
			payload.put("name", added.getName());
			return MutationOutcome.changed(ToolResults.ok(
					"Added " + added.getClass().getSimpleName() + " '" + added.getName()
							+ "' (id=" + added.getID() + ", revision=" + nextRevision + ").",
					payload));
		});
	}

	private static CallToolResult deleteComponent(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.requireString(args, "component_id", "Pass component_id from get_design.");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");

		return ctx.documents().mutate(docId, expectedRevision, "delete_component", true, managed -> {
			RocketComponent target = ctx.designService().findById(managed.document().getRocket(), componentId);
			if (target == null) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			try {
				ctx.designService().deleteComponent(managed.document().getRocket(), componentId);
			} catch (IllegalArgumentException e) {
				throw new ToolException(
						ErrorCode.INVALID_VALUE,
						e.getMessage(),
						"Call get_design(doc_id=\"" + docId + "\") and target a child component inside a stage.");
			}
			long nextRevision = managed.revision() + 1;
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", nextRevision);
			payload.put("deleted_component_id", componentId);
			return MutationOutcome.changed(ToolResults.ok(
					"Deleted component " + componentId + " (revision=" + nextRevision + ").",
					payload));
		});
	}

	private static CallToolResult moveComponent(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.requireString(args, "component_id", "Pass component_id from get_design.");
		String newParentId = ToolArgs.optionalString(args, "new_parent_id",
				"Pass new_parent_id from get_design, or omit to reorder within the current parent.");
		int index = ToolArgs.requireInt(args, "index", "Pass index as a non-negative integer.");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");
		if (index < 0) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"index must be >= 0 (got " + index + ").",
					"Pass a non-negative integer index.");
		}

		return ctx.documents().mutate(docId, expectedRevision, "move_component", true, managed -> {
			if (ctx.designService().findById(managed.document().getRocket(), componentId) == null) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			if (newParentId != null && !newParentId.isBlank()
					&& ctx.designService().findById(managed.document().getRocket(), newParentId) == null) {
				throw new ToolException(
						ErrorCode.PARENT_NOT_FOUND,
						"Target parent '" + newParentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid parent IDs.");
			}
			JsonObject moved;
			try {
				moved = ctx.designService().moveComponent(
						managed.document().getRocket(), componentId, newParentId, index);
			} catch (IllegalArgumentException e) {
				String msg = e.getMessage() == null ? "" : e.getMessage();
				ErrorCode code = msg.contains("not compatible")
						? ErrorCode.INCOMPATIBLE_PARENT
						: ErrorCode.INVALID_VALUE;
				throw new ToolException(
						code,
						msg,
						"Call list_component_types(doc_id=\"" + docId + "\") or get_design(doc_id=\"" + docId + "\").");
			}
			long nextRevision = managed.revision() + 1;
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", nextRevision);
			payload.putAll(JsonMaps.toMap(moved));
			return MutationOutcome.changed(ToolResults.ok(
					"Moved component " + componentId + " to parent " + moved.get("parent_id").getAsString()
							+ " at index " + moved.get("index").getAsInt()
							+ " (revision=" + nextRevision + ").",
					payload));
		});
	}

	@SuppressWarnings("unchecked")
	private static CallToolResult setProperties(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.requireString(args, "component_id", "Pass component_id from get_design.");
		List<Object> rawChanges = ToolArgs.requireList(args, "changes",
				"Pass changes as a non-empty list of {name, value} objects.");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");

		if (rawChanges.isEmpty()) {
			throw new ToolException(
					ErrorCode.BAD_ARGUMENT,
					"changes list cannot be empty.",
					"Pass at least one {name, value} entry in changes.");
		}
		List<PropertyChange> changes = new ArrayList<>(rawChanges.size());
		for (int i = 0; i < rawChanges.size(); i++) {
			Object item = rawChanges.get(i);
			if (!(item instanceof Map<?, ?> entryMap)) {
				throw new ToolException(
						ErrorCode.BAD_ARGUMENT,
						"changes[" + i + "] must be an object with 'name' and 'value'.",
						"Pass changes as [{name: \"...\", value: ...}].");
			}
			Map<String, Object> map = (Map<String, Object>) entryMap;
			String propName = ToolArgs.requireString(map, "name",
					"Each entry in changes requires a 'name' string.");
			if (!map.containsKey("value") || map.get("value") == null) {
				throw new ToolException(
						ErrorCode.BAD_ARGUMENT,
						"changes[" + i + "] ('" + propName + "') is missing a non-null 'value'.",
						"Provide a non-null 'value' for property '" + propName + "'.");
			}
			changes.add(new PropertyChange(propName, map.get("value")));
		}

		return ctx.documents().mutate(docId, expectedRevision, "set_properties", true, managed -> {
			if (ctx.designService().findById(managed.document().getRocket(), componentId) == null) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			List<AppliedProperty> applied;
			try {
				applied = ctx.designService().setPropertiesWithReadback(
						managed.document().getRocket(), componentId, changes);
			} catch (IllegalArgumentException e) {
				String msg = e.getMessage() == null ? "Invalid property change." : e.getMessage();
				ErrorCode code = msg.startsWith("Property is not editable:") || msg.startsWith("Property cannot be")
						? ErrorCode.INVALID_PROPERTY
						: ErrorCode.INVALID_VALUE;
				throw new ToolException(
						code,
						msg,
						"Call get_component(doc_id=\"" + docId + "\", component_id=\"" + componentId
								+ "\") to inspect editable property names, types, and enum choices.");
			} catch (Exception e) {
				throw new ToolException(
						ErrorCode.INVALID_VALUE,
						"Failed to update properties: " + e.getMessage(),
						"Call get_component(doc_id=\"" + docId + "\", component_id=\"" + componentId + "\").");
			}

			List<Map<String, Object>> appliedList = new ArrayList<>(applied.size());
			for (AppliedProperty item : applied) {
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("name", item.name());
				row.put("status", item.status());
				row.put("value_after", item.valueAfter() instanceof Enum<?> en ? en.name() : item.valueAfter());
				appliedList.add(row);
			}
			long nextRevision = managed.revision() + 1;
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", nextRevision);
			payload.put("component_id", componentId);
			payload.put("changes", appliedList);
			return MutationOutcome.changed(ToolResults.ok(
					"Updated " + appliedList.size() + " propert" + (appliedList.size() == 1 ? "y" : "ies")
							+ " on " + componentId + " (revision=" + nextRevision + ").",
					payload));
		});
	}

	private static CallToolResult setMaterial(ServerContext ctx, CallToolRequest request) {
		Map<String, Object> args = request.arguments();
		String docId = ToolArgs.requireString(args, "doc_id", "Pass doc_id from new_document or open_document.");
		String componentId = ToolArgs.requireString(args, "component_id", "Pass component_id from get_design.");
		String target = ToolArgs.requireString(args, "target", "Pass target as 'bulk', 'surface', or 'line'.");
		String materialName = ToolArgs.requireString(args, "material",
				"Pass an exact material name from list_materials.");
		Long expectedRevision = ToolArgs.optionalLong(args, "expected_revision",
				"Pass expected_revision as a non-negative integer, or omit it.");

		String normalizedTarget = target.trim().toUpperCase(Locale.ROOT);
		if (!List.of("BULK", "SURFACE", "LINE").contains(normalizedTarget)) {
			throw new ToolException(
					ErrorCode.INVALID_VALUE,
					"Invalid material target '" + target + "'.",
					"Pass target='bulk', 'surface', or 'line'.",
					Map.of("valid_values", List.of("bulk", "surface", "line")));
		}

		return ctx.documents().mutate(docId, expectedRevision, "set_material", true, managed -> {
			if (ctx.designService().findById(managed.document().getRocket(), componentId) == null) {
				throw new ToolException(
						ErrorCode.COMPONENT_NOT_FOUND,
						"Component '" + componentId + "' was not found in document " + docId + ".",
						"Call get_design(doc_id=\"" + docId + "\") to inspect valid component IDs.");
			}
			boolean changed;
			try {
				changed = ctx.designService().setMaterialIdempotent(
						managed.document().getRocket(), componentId, normalizedTarget, materialName);
			} catch (IllegalArgumentException e) {
				String msg = e.getMessage() == null ? "" : e.getMessage();
				if (msg.startsWith("Material not found:")) {
					List<String> nearest = ctx.designService().nearestMaterials(normalizedTarget, materialName, 5);
					throw new ToolException(
							ErrorCode.MATERIAL_NOT_FOUND,
							msg,
							"Call list_materials(category=\"" + normalizedTarget + "\") to find an exact material name.",
							Map.of("nearest", nearest));
				}
				throw new ToolException(
						ErrorCode.INVALID_PROPERTY,
						msg,
						"Call get_component(doc_id=\"" + docId + "\", component_id=\"" + componentId
								+ "\") to verify whether this component supports materials.");
			} catch (Exception e) {
				throw new ToolException(
						ErrorCode.INVALID_VALUE,
						"Failed to set material: " + e.getMessage(),
						"Call list_materials(category=\"" + normalizedTarget + "\").");
			}

			long resultRevision = changed ? managed.revision() + 1 : managed.revision();
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("doc_id", managed.id());
			payload.put("revision", resultRevision);
			payload.put("component_id", componentId);
			payload.put("material", materialName);
			payload.put("status", changed ? "updated" : "already_assigned");
			String summary = (changed ? "Set material '" : "Material already set to '")
					+ materialName + "' on " + componentId + " (revision=" + resultRevision + ").";
			return changed
					? MutationOutcome.changed(ToolResults.ok(summary, payload))
					: MutationOutcome.unchanged(ToolResults.ok(summary, payload));
		});
	}
}
