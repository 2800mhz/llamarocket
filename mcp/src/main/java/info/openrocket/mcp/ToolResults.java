package info.openrocket.mcp;

import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * Helpers for constructing successful MCP tool responses with both a concise
 * one-line text summary and structured JSON content.
 */
public final class ToolResults {

	private ToolResults() {
	}

	public static CallToolResult ok(String oneLineSummary, Map<String, Object> structuredContent) {
		return CallToolResult.builder()
				.addTextContent(oneLineSummary)
				.structuredContent(structuredContent)
				.isError(false)
				.build();
	}
}
