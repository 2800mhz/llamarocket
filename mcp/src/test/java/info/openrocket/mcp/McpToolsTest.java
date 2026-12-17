package info.openrocket.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.startup.OpenRocketCore;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;

class McpToolsTest {

	@BeforeAll
	static void initCore() {
		OpenRocketCore.initialize();
	}

	@Test
	@SuppressWarnings("unchecked")
	void transactionalRollbackAndRevisionGating(@TempDir Path root) {
		ServerContext ctx = new ServerContext(new ServerConfig(List.of(root)));
		Map<String, SyncToolSpecification> tools = toolsByName(ctx);

		Map<String, Object> created = ok(tools, "new_document", Map.of("template", "basic"));
		String docId = (String) created.get("doc_id");
		String bodyId = findIdByType((Map<String, Object>) created.get("rocket"), "BodyTube");
		assertNotNull(bodyId);

		Map<String, Object> beforeComp = ok(tools, "get_component",
				Map.of("doc_id", docId, "component_id", bodyId));
		double originalLength = ((Number) ((Map<String, Object>) ((Map<String, Object>)
				beforeComp.get("properties")).get("length")).get("value")).doubleValue();

		// Batch with one valid and one invalid property must roll back completely.
		CallToolResult failed = call(tools, "set_properties", Map.of(
				"doc_id", docId,
				"component_id", bodyId,
				"changes", List.of(
						Map.of("name", "length", "value", 0.75),
						Map.of("name", "does_not_exist", "value", 1.0))));
		assertTrue(Boolean.TRUE.equals(failed.isError()));
		assertTrue(firstText(failed).contains("INVALID_PROPERTY"), firstText(failed));

		Map<String, Object> afterComp = ok(tools, "get_component",
				Map.of("doc_id", docId, "component_id", bodyId));
		double afterLength = ((Number) ((Map<String, Object>) ((Map<String, Object>)
				afterComp.get("properties")).get("length")).get("value")).doubleValue();
		assertEquals(originalLength, afterLength, 1e-9);
		assertEquals(0, ((Number) afterComp.get("revision")).intValue());

		// Stale expected_revision must fail with REVISION_MISMATCH.
		CallToolResult stale = call(tools, "set_properties", Map.of(
				"doc_id", docId,
				"component_id", bodyId,
				"expected_revision", 5,
				"changes", List.of(Map.of("name", "length", "value", 0.50))));
		assertTrue(Boolean.TRUE.equals(stale.isError()));
		assertTrue(firstText(stale).contains("REVISION_MISMATCH"), firstText(stale));
	}

	@Test
	@SuppressWarnings("unchecked")
	void stableIdsAcrossAddMoveDeleteAndUndo(@TempDir Path root) {
		ServerContext ctx = new ServerContext(new ServerConfig(List.of(root)));
		Map<String, SyncToolSpecification> tools = toolsByName(ctx);

		Map<String, Object> created = ok(tools, "new_document", Map.of("template", "basic"));
		String docId = (String) created.get("doc_id");
		String stageId = findIdByType((Map<String, Object>) created.get("rocket"), "AxialStage");
		String bodyId = findIdByType((Map<String, Object>) created.get("rocket"), "BodyTube");

		List<String> survivorIds = new ArrayList<>();
		ctx.documents().read(docId, managed -> {
			for (RocketComponent c : managed.document().getRocket()) {
				survivorIds.add(c.getID().toString());
			}
			return null;
		});

		Map<String, Object> types = ok(tools, "list_component_types",
				Map.of("doc_id", docId, "parent_id", stageId));
		List<Map<String, Object>> allowed = (List<Map<String, Object>>) types.get("allowed");
		assertTrue(allowed.stream().anyMatch(m -> "BodyTube".equals(m.get("type"))));

		Map<String, Object> added = ok(tools, "add_component", Map.of(
				"doc_id", docId, "parent_id", stageId, "type", "BodyTube", "name", "Extra Tube"));
		String addedId = (String) added.get("component_id");

		ok(tools, "move_component", Map.of(
				"doc_id", docId, "component_id", addedId, "index", 0));

		// Move a child inside BodyTube and verify survivor IDs remain unchanged.
		String parachuteId = findIdByType((Map<String, Object>) created.get("rocket"), "Parachute");
		ok(tools, "move_component", Map.of(
				"doc_id", docId, "component_id", parachuteId, "new_parent_id", bodyId, "index", 0));

		ok(tools, "delete_component", Map.of("doc_id", docId, "component_id", addedId));

		ctx.documents().read(docId, managed -> {
			OpenRocketDocument doc = managed.document();
			for (String id : survivorIds) {
				assertNotNull(ctx.designService().findById(doc.getRocket(), id),
						"Survivor ID missing after add/move/delete: " + id);
			}
			doc.undo();
			for (String id : survivorIds) {
				assertNotNull(ctx.designService().findById(doc.getRocket(), id),
						"Survivor ID missing after undo: " + id);
			}
			return null;
		});
	}

	@Test
	@SuppressWarnings("unchecked")
	void endToEndMotorSelectionConvergence(@TempDir Path root) {
		ServerContext ctx = new ServerContext(new ServerConfig(List.of(root)));
		Map<String, SyncToolSpecification> tools = toolsByName(ctx);

		Map<String, Object> created = ok(tools, "new_document",
				Map.of("template", "basic", "payload_mass_kg", 0.1));
		String docId = (String) created.get("doc_id");
		String bodyId = findIdByType((Map<String, Object>) created.get("rocket"), "BodyTube");
		String finsId = findIdByType((Map<String, Object>) created.get("rocket"), "TrapezoidFinSet");
		String mountId = findIdByType((Map<String, Object>) created.get("rocket"), "InnerTube");
		assertNotNull(bodyId);
		assertNotNull(finsId);
		assertNotNull(mountId);

		// Tune airframe/fins for stability and configure a 24 mm motor mount for 300 m target.
		ok(tools, "set_properties", Map.of(
				"doc_id", docId,
				"component_id", bodyId,
				"changes", List.of(Map.of("name", "length", "value", 0.55))));
		ok(tools, "set_properties", Map.of(
				"doc_id", docId,
				"component_id", finsId,
				"changes", List.of(
						Map.of("name", "height", "value", 0.075),
						Map.of("name", "rootchord", "value", 0.11))));
		ok(tools, "set_properties", Map.of(
				"doc_id", docId,
				"component_id", mountId,
				"changes", List.of(
						Map.of("name", "outerradius", "value", 0.0125),
						Map.of("name", "thickness", "value", 0.0005),
						Map.of("name", "length", "value", 0.10))));

		ok(tools, "set_simulation_conditions", Map.of(
				"doc_id", docId,
				"conditions", Map.of("wind_speed_m_s", 0.0, "wind_deviation_m_s", 0.0, "random_seed", 2800)));

		double targetApogee = 300.0;
		Map<String, Object> suggested = ok(tools, "suggest_motors", Map.of(
				"doc_id", docId,
				"mount_component_id", mountId,
				"target_apogee_m", targetApogee,
				"max_results", 8));
		List<Map<String, Object>> candidates = (List<Map<String, Object>>) suggested.get("candidates");
		assertFalse(candidates.isEmpty(), "Expected motor candidates for 300m apogee");
		String bestDesignation = (String) candidates.get(0).get("designation");

		Map<String, Object> assigned = ok(tools, "assign_motor", Map.of(
				"doc_id", docId, "component_id", mountId, "motor", bestDesignation));
		assertEquals("assigned", assigned.get("status"));

		// Re-assigning the same motor must be idempotent without bumping revision.
		long revBefore = ((Number) assigned.get("revision")).longValue();
		Map<String, Object> reassigned = ok(tools, "assign_motor", Map.of(
				"doc_id", docId, "component_id", mountId, "motor", bestDesignation));
		assertEquals("already_assigned", reassigned.get("status"));
		assertEquals(revBefore, ((Number) reassigned.get("revision")).longValue());

		Map<String, Object> designAfterMotor = ok(tools, "get_design", Map.of("doc_id", docId));
		Map<String, Object> stability = (Map<String, Object>) designAfterMotor.get("stability");
		double calibers = ((Number) stability.get("calibers")).doubleValue();
		assertTrue(calibers >= 0.5, "Expected positive stability >= 0.5 calibers, got " + calibers);

		Map<String, Object> sim = ok(tools, "run_simulation", Map.of("doc_id", docId));
		double apogeeM = ((Number) sim.get("apogee_m")).doubleValue();
		assertTrue(Math.abs(apogeeM - targetApogee) <= targetApogee * 0.25,
				"Expected simulated apogee near " + targetApogee + "m, got " + apogeeM
						+ ", suggested=" + suggested);
	}

	private static Map<String, SyncToolSpecification> toolsByName(ServerContext ctx) {
		Map<String, SyncToolSpecification> map = new LinkedHashMap<>();
		for (SyncToolSpecification spec : McpServerFactory.toolSpecifications(ctx)) {
			map.put(spec.tool().name(), spec);
		}
		return map;
	}

	private static CallToolResult call(Map<String, SyncToolSpecification> tools, String name, Map<String, Object> args) {
		SyncToolSpecification spec = tools.get(name);
		assertNotNull(spec, "Missing tool: " + name);
		return spec.callHandler().apply(null, CallToolRequest.builder().name(name).arguments(args).build());
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> ok(Map<String, SyncToolSpecification> tools, String name, Map<String, Object> args) {
		CallToolResult res = call(tools, name, args);
		assertFalse(Boolean.TRUE.equals(res.isError()), name + " failed: " + firstText(res));
		return (Map<String, Object>) res.structuredContent();
	}

	private static String firstText(CallToolResult result) {
		if (result == null || result.content() == null || result.content().isEmpty()) {
			return "<empty>";
		}
		Object first = result.content().get(0);
		return first instanceof TextContent t ? t.text() : String.valueOf(first);
	}

	@SuppressWarnings("unchecked")
	private static String findIdByType(Map<String, Object> node, String type) {
		if (node == null) {
			return null;
		}
		if (type.equals(node.get("type"))) {
			return (String) node.get("id");
		}
		Object children = node.get("children");
		if (children instanceof List<?> list) {
			for (Object child : list) {
				String found = findIdByType((Map<String, Object>) child, type);
				if (found != null) {
					return found;
				}
			}
		}
		return null;
	}
}
