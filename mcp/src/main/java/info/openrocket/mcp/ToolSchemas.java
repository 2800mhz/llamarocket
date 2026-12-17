package info.openrocket.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;

/**
 * Builders for JSON Schema tool definitions and MCP tool annotations.
 */
public final class ToolSchemas {

	private ToolSchemas() {
	}

	public static Tool readOnlyTool(String name, String title, String description, Map<String, Object> inputSchema) {
		ToolAnnotations annotations = ToolAnnotations.builder()
				.title(title)
				.readOnlyHint(true)
				.destructiveHint(false)
				.idempotentHint(true)
				.openWorldHint(false)
				.build();
		return Tool.builder(name, inputSchema)
				.title(title)
				.description(description)
				.annotations(annotations)
				.build();
	}

	public static Tool mutatingTool(String name, String title, String description,
			Map<String, Object> inputSchema, boolean destructive, boolean idempotent) {
		ToolAnnotations annotations = ToolAnnotations.builder()
				.title(title)
				.readOnlyHint(false)
				.destructiveHint(destructive)
				.idempotentHint(idempotent)
				.openWorldHint(false)
				.build();
		return Tool.builder(name, inputSchema)
				.title(title)
				.description(description)
				.annotations(annotations)
				.build();
	}

	public static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
		Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("type", "object");
		schema.put("properties", properties);
		if (required != null && !required.isEmpty()) {
			schema.put("required", required);
		}
		schema.put("additionalProperties", false);
		return schema;
	}

	public static Map<String, Object> stringProp(String description) {
		Map<String, Object> prop = new LinkedHashMap<>();
		prop.put("type", "string");
		prop.put("description", description);
		return prop;
	}

	public static Map<String, Object> enumProp(String description, List<String> values) {
		Map<String, Object> prop = new LinkedHashMap<>();
		prop.put("type", "string");
		prop.put("enum", values);
		prop.put("description", description);
		return prop;
	}

	public static Map<String, Object> numberProp(String description, Double minimum, Double maximum) {
		Map<String, Object> prop = new LinkedHashMap<>();
		prop.put("type", "number");
		if (minimum != null) {
			prop.put("minimum", minimum);
		}
		if (maximum != null) {
			prop.put("maximum", maximum);
		}
		prop.put("description", description);
		return prop;
	}

	public static Map<String, Object> integerProp(String description, Integer minimum, Integer maximum) {
		Map<String, Object> prop = new LinkedHashMap<>();
		prop.put("type", "integer");
		if (minimum != null) {
			prop.put("minimum", minimum);
		}
		if (maximum != null) {
			prop.put("maximum", maximum);
		}
		prop.put("description", description);
		return prop;
	}

	public static Map<String, Object> booleanProp(String description) {
		Map<String, Object> prop = new LinkedHashMap<>();
		prop.put("type", "boolean");
		prop.put("description", description);
		return prop;
	}

	public static Map<String, Object> arrayProp(String description, Map<String, Object> itemsSchema) {
		Map<String, Object> prop = new LinkedHashMap<>();
		prop.put("type", "array");
		prop.put("items", itemsSchema);
		prop.put("description", description);
		return prop;
	}

	public static Map<String, Object> expectedRevisionProp() {
		return integerProp(
				"Optional optimistic-concurrency check. If set and not equal to the document's current revision, "
						+ "the call fails with REVISION_MISMATCH without modifying the document.",
				0, null);
	}
}
