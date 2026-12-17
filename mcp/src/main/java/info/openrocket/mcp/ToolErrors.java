package info.openrocket.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * Shapes all MCP tool failures into structured {@code isError=true} responses
 * with an actionable next step and no raw stack traces.
 */
public final class ToolErrors {

	private static final Logger LOG = LoggerFactory.getLogger(ToolErrors.class);

	private ToolErrors() {
	}

	public static CallToolResult fromToolException(ToolException exception) {
		return error(exception.code(), exception.getMessage(), exception.next(), exception.details());
	}

	public static CallToolResult fromUnexpected(String toolName, Throwable throwable) {
		LOG.error("Unexpected failure executing MCP tool {}", toolName, throwable);
		return error(
				ErrorCode.INTERNAL,
				"Unexpected failure in " + toolName + "; see server stderr log for details.",
				"Verify your arguments with get_design or retry the operation.",
				Map.of());
	}

	public static CallToolResult error(ErrorCode code, String message, String next, Map<String, Object> details) {
		Map<String, Object> errorObj = new LinkedHashMap<>();
		errorObj.put("code", code.name());
		errorObj.put("message", message);
		errorObj.put("next", next);
		if (details != null && !details.isEmpty()) {
			errorObj.putAll(details);
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("error", errorObj);

		String text = "ERROR " + code.name() + ": " + message + " NEXT: " + next;
		return CallToolResult.builder()
				.addTextContent(text)
				.structuredContent(payload)
				.isError(true)
				.build();
	}
}
