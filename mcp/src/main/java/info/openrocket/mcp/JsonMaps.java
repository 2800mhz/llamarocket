package info.openrocket.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Converts Gson JSON trees returned by {@code core.ai.tools} into plain Java
 * {@link Map} / {@link List} / scalar structures for the MCP SDK JSON mapper.
 */
public final class JsonMaps {

	private JsonMaps() {
	}

	public static Map<String, Object> toMap(JsonObject object) {
		Map<String, Object> result = new LinkedHashMap<>();
		if (object == null) {
			return result;
		}
		for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
			result.put(entry.getKey(), toJavaObject(entry.getValue()));
		}
		return result;
	}

	public static List<Object> toList(JsonArray array) {
		List<Object> result = new ArrayList<>();
		if (array == null) {
			return result;
		}
		for (JsonElement element : array) {
			result.add(toJavaObject(element));
		}
		return result;
	}

	public static Object toJavaObject(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return null;
		}
		if (element.isJsonObject()) {
			return toMap(element.getAsJsonObject());
		}
		if (element.isJsonArray()) {
			return toList(element.getAsJsonArray());
		}
		JsonPrimitive primitive = element.getAsJsonPrimitive();
		if (primitive.isBoolean()) {
			return primitive.getAsBoolean();
		}
		if (primitive.isNumber()) {
			Number number = primitive.getAsNumber();
			String raw = primitive.getAsString();
			if (raw.indexOf('.') >= 0 || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
				return number.doubleValue();
			}
			long longValue = number.longValue();
			if (longValue >= Integer.MIN_VALUE && longValue <= Integer.MAX_VALUE) {
				return (int) longValue;
			}
			return longValue;
		}
		return primitive.getAsString();
	}
}
