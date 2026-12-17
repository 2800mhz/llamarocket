package info.openrocket.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import info.openrocket.core.database.Database;
import info.openrocket.core.database.Databases;
import info.openrocket.core.database.motor.ThrustCurveMotorSet;
import info.openrocket.core.material.Material;
import info.openrocket.core.motor.ThrustCurveMotor;
import info.openrocket.core.startup.Application;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceTemplateSpecification;
import io.modelcontextprotocol.spec.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.spec.McpSchema.Resource;
import io.modelcontextprotocol.spec.McpSchema.ResourceTemplate;
import io.modelcontextprotocol.spec.McpSchema.TextResourceContents;

/**
 * Static MCP resources and resource templates exposing design, material DB, and
 * motor DB metadata.
 */
public final class McpResources {

	private static final Gson GSON = new GsonBuilder().create();
	private static final String DESIGN_URI_TEMPLATE = "rocket://{doc_id}/design";
	private static final String MATERIALS_URI = "openrocket://materials";
	private static final String MOTORS_URI = "openrocket://motors";

	private McpResources() {
	}

	public static List<SyncResourceSpecification> resourceSpecifications(ServerContext ctx) {
		Resource materials = Resource.builder()
				.uri(MATERIALS_URI)
				.name("materials-metadata")
				.title("OpenRocket Material Database Metadata")
				.description("Counts and groups for BULK, SURFACE, and LINE materials in OpenRocket.")
				.mimeType("application/json")
				.build();
		SyncResourceSpecification materialsSpec = new SyncResourceSpecification(
				materials, (ex, req) -> readMaterialsMetadata());

		Resource motors = Resource.builder()
				.uri(MOTORS_URI)
				.name("motors-metadata")
				.title("OpenRocket Motor Database Metadata")
				.description("Total motor count, impulse-class histogram, and diameter histogram.")
				.mimeType("application/json")
				.build();
		SyncResourceSpecification motorsSpec = new SyncResourceSpecification(
				motors, (ex, req) -> readMotorsMetadata());

		return List.of(materialsSpec, motorsSpec);
	}

	public static List<SyncResourceTemplateSpecification> resourceTemplateSpecifications(ServerContext ctx) {
		ResourceTemplate designTemplate = ResourceTemplate.builder()
				.uriTemplate(DESIGN_URI_TEMPLATE)
				.name("rocket-design")
				.title("Open Rocket Design")
				.description("Compact design JSON (tree, totals, stability, motors, simulations) for an open document.")
				.mimeType("application/json")
				.build();
		SyncResourceTemplateSpecification designSpec = new SyncResourceTemplateSpecification(
				designTemplate, (ex, req) -> readDesignResource(ctx, req.uri()));
		return List.of(designSpec);
	}

	private static ReadResourceResult readDesignResource(ServerContext ctx, String uri) {
		String prefix = "rocket://";
		String suffix = "/design";
		if (uri == null || !uri.startsWith(prefix) || !uri.endsWith(suffix)) {
			throw new IllegalArgumentException("Invalid rocket design URI: " + uri);
		}
		String docId = uri.substring(prefix.length(), uri.length() - suffix.length());
		String json = ctx.documents().read(docId, managed -> {
			JsonObject summary = ctx.designService().designSummary(managed.document(), null, 6);
			summary.addProperty("doc_id", managed.id());
			summary.addProperty("revision", managed.revision());
			return GSON.toJson(summary);
		});
		return new ReadResourceResult(List.of(new TextResourceContents(uri, "application/json", json)));
	}

	private static ReadResourceResult readMaterialsMetadata() {
		Map<String, Object> root = new LinkedHashMap<>();
		Map<String, Integer> counts = new LinkedHashMap<>();
		Map<String, List<String>> groups = new LinkedHashMap<>();
		for (Material.Type type : List.of(Material.Type.BULK, Material.Type.SURFACE, Material.Type.LINE)) {
			Database<Material> db = Databases.getDatabase(type);
			int count = 0;
			Map<String, Boolean> seenGroups = new TreeMap<>();
			for (Material m : db) {
				count++;
				seenGroups.put(String.valueOf(m.getGroup()), Boolean.TRUE);
			}
			counts.put(type.name(), count);
			groups.put(type.name(), List.copyOf(seenGroups.keySet()));
		}
		root.put("counts", counts);
		root.put("groups", groups);
		return new ReadResourceResult(List.of(new TextResourceContents(MATERIALS_URI, "application/json", GSON.toJson(root))));
	}

	private static ReadResourceResult readMotorsMetadata() {
		int total = 0;
		Map<String, Integer> impulseHistogram = new TreeMap<>();
		Map<String, Integer> diameterHistogramMm = new TreeMap<>();
		for (ThrustCurveMotorSet set : Application.getThrustCurveMotorSetDatabase().getMotorSets()) {
			for (ThrustCurveMotor tcm : set.getMotors()) {
				total++;
				String impulseClass = impulseClassLetter(tcm.getTotalImpulseEstimate());
				impulseHistogram.merge(impulseClass, 1, Integer::sum);
				String diaMm = String.format(java.util.Locale.ROOT, "%.1f", tcm.getDiameter() * 1000.0);
				diameterHistogramMm.merge(diaMm, 1, Integer::sum);
			}
		}
		Map<String, Object> root = new LinkedHashMap<>();
		root.put("count", total);
		root.put("impulse_classes", impulseHistogram);
		root.put("diameters_mm", diameterHistogramMm);
		return new ReadResourceResult(List.of(new TextResourceContents(MOTORS_URI, "application/json", GSON.toJson(root))));
	}

	public static String impulseClassLetter(double totalImpulseNs) {
		if (totalImpulseNs <= 0.3125) return "1/4A";
		if (totalImpulseNs <= 0.625) return "1/2A";
		if (totalImpulseNs <= 2.5) return "A";
		double threshold = 5.0;
		for (char c = 'B'; c <= 'O'; c++) {
			if (totalImpulseNs <= threshold) {
				return String.valueOf(c);
			}
			threshold *= 2.0;
		}
		return "O+";
	}
}
