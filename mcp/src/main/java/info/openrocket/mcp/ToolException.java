package info.openrocket.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Domain exception raised inside MCP tool handlers and converted into an
 * actionable {@code CallToolResult(isError=true)} by {@link ToolErrors}.
 */
public final class ToolException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final ErrorCode code;
	private final String next;
	private final Map<String, Object> details;

	public ToolException(ErrorCode code, String message, String next) {
		this(code, message, next, Collections.emptyMap());
	}

	public ToolException(ErrorCode code, String message, String next, Map<String, Object> details) {
		super(message);
		this.code = code;
		this.next = next;
		this.details = details == null ? Collections.emptyMap()
				: Collections.unmodifiableMap(new LinkedHashMap<>(details));
	}

	public ErrorCode code() {
		return code;
	}

	public String next() {
		return next;
	}

	public Map<String, Object> details() {
		return details;
	}
}
