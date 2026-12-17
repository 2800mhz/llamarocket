package info.openrocket.mcp;

import java.util.List;
import java.util.Map;

/**
 * Argument extraction helpers with consistent {@link ErrorCode#BAD_ARGUMENT}
 * validation messages.
 */
public final class ToolArgs {

	private ToolArgs() {
	}

	public static String requireString(Map<String, Object> args, String name, String next) {
		String value = optionalString(args, name, next);
		if (value == null || value.isBlank()) {
			throw new ToolException(ErrorCode.BAD_ARGUMENT,
					"Missing required string argument '" + name + "'.",
					next);
		}
		return value;
	}

	public static String optionalString(Map<String, Object> args, String name, String next) {
		if (args == null || !args.containsKey(name) || args.get(name) == null) {
			return null;
		}
		Object raw = args.get(name);
		if (raw instanceof String str) {
			return str;
		}
		throw new ToolException(ErrorCode.BAD_ARGUMENT,
				"Argument '" + name + "' must be a string, got " + raw.getClass().getSimpleName() + ".",
				next);
	}

	public static int requireInt(Map<String, Object> args, String name, String next) {
		Integer value = optionalInt(args, name, next);
		if (value == null) {
			throw new ToolException(ErrorCode.BAD_ARGUMENT,
					"Missing required integer argument '" + name + "'.",
					next);
		}
		return value;
	}

	public static Integer optionalInt(Map<String, Object> args, String name, String next) {
		Long value = optionalLong(args, name, next);
		if (value == null) {
			return null;
		}
		if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
			throw new ToolException(ErrorCode.BAD_ARGUMENT,
					"Argument '" + name + "' is out of integer range: " + value + ".",
					next);
		}
		return value.intValue();
	}

	public static Long optionalLong(Map<String, Object> args, String name, String next) {
		if (args == null || !args.containsKey(name) || args.get(name) == null) {
			return null;
		}
		Object raw = args.get(name);
		if (raw instanceof Integer i) {
			return i.longValue();
		}
		if (raw instanceof Long l) {
			return l;
		}
		if (raw instanceof Number n) {
			double d = n.doubleValue();
			if (Double.isFinite(d) && d == Math.rint(d)) {
				return (long) d;
			}
		}
		throw new ToolException(ErrorCode.BAD_ARGUMENT,
				"Argument '" + name + "' must be an integer.",
				next);
	}

	public static Double optionalDouble(Map<String, Object> args, String name, String next) {
		if (args == null || !args.containsKey(name) || args.get(name) == null) {
			return null;
		}
		Object raw = args.get(name);
		if (raw instanceof Number n) {
			double d = n.doubleValue();
			if (!Double.isFinite(d)) {
				throw new ToolException(ErrorCode.BAD_ARGUMENT,
						"Argument '" + name + "' must be a finite number.",
						next);
			}
			return d;
		}
		throw new ToolException(ErrorCode.BAD_ARGUMENT,
				"Argument '" + name + "' must be a number.",
				next);
	}

	public static Boolean optionalBoolean(Map<String, Object> args, String name, String next) {
		if (args == null || !args.containsKey(name) || args.get(name) == null) {
			return null;
		}
		Object raw = args.get(name);
		if (raw instanceof Boolean b) {
			return b;
		}
		throw new ToolException(ErrorCode.BAD_ARGUMENT,
				"Argument '" + name + "' must be a boolean.",
				next);
	}

	@SuppressWarnings("unchecked")
	public static List<Object> requireList(Map<String, Object> args, String name, String next) {
		if (args == null || !args.containsKey(name) || args.get(name) == null) {
			throw new ToolException(ErrorCode.BAD_ARGUMENT,
					"Missing required array argument '" + name + "'.",
					next);
		}
		Object raw = args.get(name);
		if (raw instanceof List<?> list) {
			return (List<Object>) list;
		}
		throw new ToolException(ErrorCode.BAD_ARGUMENT,
				"Argument '" + name + "' must be an array.",
				next);
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> requireMap(Map<String, Object> args, String name, String next) {
		if (args == null || !args.containsKey(name) || args.get(name) == null) {
			throw new ToolException(ErrorCode.BAD_ARGUMENT,
					"Missing required object argument '" + name + "'.",
					next);
		}
		Object raw = args.get(name);
		if (raw instanceof Map<?, ?> map) {
			return (Map<String, Object>) map;
		}
		throw new ToolException(ErrorCode.BAD_ARGUMENT,
				"Argument '" + name + "' must be an object.",
				next);
	}
}
