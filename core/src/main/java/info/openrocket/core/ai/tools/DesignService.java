package info.openrocket.core.ai.tools;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import info.openrocket.core.aerodynamics.BarrowmanCalculator;
import info.openrocket.core.aerodynamics.FlightConditions;
import info.openrocket.core.database.Database;
import info.openrocket.core.database.Databases;
import info.openrocket.core.document.OpenRocketDocument;
import info.openrocket.core.document.Simulation;
import info.openrocket.core.logging.WarningSet;
import info.openrocket.core.masscalc.MassCalculator;
import info.openrocket.core.masscalc.RigidBody;
import info.openrocket.core.material.Material;
import info.openrocket.core.motor.MotorConfiguration;
import info.openrocket.core.rocketcomponent.AxialStage;
import info.openrocket.core.rocketcomponent.BodyTube;
import info.openrocket.core.rocketcomponent.EngineBlock;
import info.openrocket.core.rocketcomponent.FlightConfiguration;
import info.openrocket.core.rocketcomponent.InnerTube;
import info.openrocket.core.rocketcomponent.MassComponent;
import info.openrocket.core.rocketcomponent.MotorMount;
import info.openrocket.core.rocketcomponent.NoseCone;
import info.openrocket.core.rocketcomponent.Parachute;
import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.core.rocketcomponent.ShockCord;
import info.openrocket.core.rocketcomponent.TrapezoidFinSet;
import info.openrocket.core.rocketcomponent.position.AxialMethod;
import info.openrocket.core.simulation.FlightData;
import info.openrocket.core.simulation.FlightDataBranch;
import info.openrocket.core.simulation.FlightDataType;
import info.openrocket.core.unit.CaliberUnit;
import info.openrocket.core.util.CoordinateIF;
import info.openrocket.core.util.MathUtil;

/**
 * Safe, model-independent design service for the LlamaRocket MCP server and any
 * other headless client.
 *
 * <p>The language model never receives a Java object or arbitrary reflection access.
 * This service discovers readable/editable bean properties and exposes JSON-safe
 * values while keeping mutations constrained to RocketComponent setters with
 * supported scalar types.  All methods are plain and deterministic: no JSON-RPC, no
 * LLM calls and no Swing dependencies live here.
 */
public final class DesignService {

	private static final String COMPONENT_PACKAGE = "info.openrocket.core.rocketcomponent.";
	private static final Set<String> BLOCKED_PROPERTIES = Set.of(
			"class", "id", "parent", "children", "root", "rocket", "mutex",
			"componentname", "childposition", "stage", "stageid", "modid", "relativetostage");
	private static final Map<String, String> UNITS = createUnits();

	/** Upper bound of components returned by a single design summary. */
	private static final int MAX_SUMMARY_NODES = 400;
	private static final int MAX_SUMMARY_DEPTH = 12;

	private static final List<String> CONCRETE_COMPONENT_TYPES = List.of(
			"AxialStage", "ParallelStage", "PodSet",
			"NoseCone", "BodyTube", "Transition",
			"TrapezoidFinSet", "EllipticalFinSet", "FreeformFinSet", "TubeFinSet",
			"LaunchLug", "RailButton",
			"InnerTube", "TubeCoupler", "CenteringRing", "Bulkhead", "EngineBlock",
			"MassComponent", "Parachute", "Streamer", "ShockCord", "Sleeve");

	public JsonObject inspectRocket(Rocket rocket) {
		JsonObject result = new JsonObject();
		result.addProperty("schema_version", 1);
		result.addProperty("units", "SI");
		result.add("root", inspectComponent(rocket));
		return result;
	}

	/** Compact tree used in every model turn; detailed properties are returned only on demand. */
	public JsonObject inspectSummary(RocketComponent component) {
		return summarize(component, 0, Integer.MAX_VALUE, new int[] { Integer.MAX_VALUE }).tree();
	}

	/**
	 * Depth-limited compact tree.  Depth beyond {@code maxDepth} or the node budget
	 * marks the result {@code truncated} instead of growing without bound.
	 */
	public JsonObject inspectSummary(RocketComponent component, int maxDepth) {
		return summarize(component, 0, maxDepth, new int[] { MAX_SUMMARY_NODES }).tree();
	}

	/**
	 * Assembles the full {@code get_design} payload: compact tree, totals,
	 * stability, motors and simulations for the document's selected configuration.
	 */
	public JsonObject designSummary(OpenRocketDocument document, String componentId, int maxDepth) {
		Rocket rocket = document.getRocket();
		RocketComponent root = rocket;
		if (componentId != null && !componentId.isBlank()) {
			root = requireComponent(rocket, componentId);
		}
		int depth = Math.max(1, Math.min(maxDepth, MAX_SUMMARY_DEPTH));
		Summary summary = summarize(root, 0, depth, new int[] { MAX_SUMMARY_NODES });
		FlightConfiguration config = rocket.getSelectedConfiguration();

		JsonObject result = new JsonObject();
		result.addProperty("units", "SI");
		result.addProperty("name", rocket.getName());
		result.addProperty("component_id", root.getID().toString());
		result.add("rocket", summary.tree());
		result.addProperty("truncated", summary.truncated());
		result.add("totals", totals(config));
		result.add("stability", stability(document, config));
		result.add("motors", motors(rocket, config));
		result.add("simulations", SimulationService.listSimulations(document));
		return result;
	}

	/** Launch mass and center of gravity of the given configuration. */
	public JsonObject totals(FlightConfiguration config) {
		config.update();
		JsonObject totals = new JsonObject();
		RigidBody launch = MassCalculator.calculateLaunch(config);
		if (launch.getMass() > MassCalculator.MIN_MASS) {
			totals.addProperty("mass_kg", launch.getMass());
			totals.addProperty("cg_m", launch.getCM().getX());
		}
		return totals;
	}

	/**
	 * Stability margin of the given configuration.  Simulation-derived launch
	 * values are preferred when a simulation has already run; otherwise the values
	 * are computed headless from the mass and Barrowman calculators.  The
	 * {@code source} field always reports which path was used.
	 */
	public JsonObject stability(OpenRocketDocument document, FlightConfiguration config) {
		config.update();
		JsonObject fromSimulation = simulationLaunchStability(document);
		if (fromSimulation != null) {
			return fromSimulation;
		}

		JsonObject stability = new JsonObject();
		stability.addProperty("source", "computed");
		RigidBody launch = MassCalculator.calculateLaunch(config);
		if (launch.getMass() <= MassCalculator.MIN_MASS) {
			return stability;
		}
		double cg = launch.getCM().getX();
		stability.addProperty("cg_m", cg);

		BarrowmanCalculator calculator = new BarrowmanCalculator();
		FlightConditions conditions = new FlightConditions(config);
		WarningSet warnings = new WarningSet();
		calculator.checkGeometry(config, config.getRocket(), warnings);
		CoordinateIF cp = calculator.getCP(config, conditions, warnings);
		if (cp == null || cp.getWeight() <= MathUtil.EPSILON) {
			return stability;
		}
		double caliber = CaliberUnit.calculateCaliber(config);
		stability.addProperty("cp_m", cp.getX());
		if (Double.isFinite(caliber) && caliber > 0) {
			stability.addProperty("caliber_m", caliber);
			stability.addProperty("calibers", (cp.getX() - cg) / caliber);
		}
		return stability;
	}

	/** Motors currently assigned in the selected configuration, keyed by mount id. */
	public JsonArray motors(Rocket rocket, FlightConfiguration config) {
		JsonArray motors = new JsonArray();
		for (RocketComponent component : rocket) {
			if (!(component instanceof MotorMount mount)) {
				continue;
			}
			MotorConfiguration motorConfig = mount.getMotorConfig(config.getId());
			if (motorConfig == null || motorConfig.getMotor() == null) {
				continue;
			}
			JsonObject motor = new JsonObject();
			motor.addProperty("mount_id", component.getID().toString());
			motor.addProperty("mount_name", component.getName());
			motor.addProperty("designation", motorConfig.getMotor().getDesignation());
			motors.add(motor);
		}
		return motors;
	}

	public JsonObject inspectComponent(RocketComponent component) {
		JsonObject result = new JsonObject();
		result.addProperty("id", component.getID().toString());
		result.addProperty("name", component.getName());
		result.addProperty("type", component.getClass().getSimpleName());
		result.addProperty("path", componentPath(component));
		result.add("properties", discoverProperties(component));
		addMaterial(result, component);

		JsonArray children = new JsonArray();
		for (RocketComponent child : component.getChildren()) {
			children.add(inspectComponent(child));
		}
		result.add("children", children);
		return result;
	}

	/**
	 * Inspects a single component without recursing into its children, returning
	 * its parent id, path, live properties, material, and assigned motor (if any).
	 */
	public JsonObject inspectSingleComponent(Rocket rocket, String componentId) {
		RocketComponent component = requireComponent(rocket, componentId);
		JsonObject result = new JsonObject();
		result.addProperty("id", component.getID().toString());
		result.addProperty("name", component.getName());
		result.addProperty("type", component.getClass().getSimpleName());
		if (component.getParent() != null) {
			result.addProperty("parent_id", component.getParent().getID().toString());
		}
		result.addProperty("path", componentPath(component));
		result.add("properties", discoverProperties(component));
		addMaterial(result, component);
		if (component instanceof MotorMount mount) {
			FlightConfiguration config = rocket.getSelectedConfiguration();
			MotorConfiguration motorConfig = mount.getMotorConfig(config.getId());
			if (motorConfig != null && motorConfig.getMotor() != null) {
				JsonObject motor = new JsonObject();
				motor.addProperty("designation", motorConfig.getMotor().getDesignation());
				if (motorConfig.getMotor() instanceof info.openrocket.core.motor.ThrustCurveMotor tcm
						&& tcm.getManufacturer() != null) {
					motor.addProperty("manufacturer", tcm.getManufacturer().getSimpleName());
				}
				result.add("motor", motor);
			}
		}
		return result;
	}

	/**
	 * Lists all concrete component types compatible with {@code parentId} (or the
	 * rocket root when {@code parentId} is null/blank) using live {@code isCompatible} checks.
	 */
	public JsonObject listComponentTypes(Rocket rocket, String parentId) {
		RocketComponent parent = (parentId == null || parentId.isBlank())
				? rocket
				: requireComponent(rocket, parentId);
		JsonObject result = new JsonObject();
		JsonObject parentInfo = new JsonObject();
		parentInfo.addProperty("id", parent.getID().toString());
		parentInfo.addProperty("type", parent.getClass().getSimpleName());
		result.add("parent", parentInfo);

		JsonArray allowed = new JsonArray();
		for (String typeName : CONCRETE_COMPONENT_TYPES) {
			try {
				Class<?> rawClass = Class.forName(COMPONENT_PACKAGE + typeName);
				if (!RocketComponent.class.isAssignableFrom(rawClass) || Modifier.isAbstract(rawClass.getModifiers())) {
					continue;
				}
				Constructor<?> ctor = rawClass.getDeclaredConstructor();
				if (!Modifier.isPublic(ctor.getModifiers())) {
					continue;
				}
				RocketComponent candidate = (RocketComponent) ctor.newInstance();
				if (parent.isCompatible(candidate)) {
					JsonObject entry = new JsonObject();
					entry.addProperty("type", typeName);
					entry.addProperty("summary", candidate.getComponentName());
					allowed.add(entry);
				}
			} catch (ReflectiveOperationException ignored) {
				// Skip any component class that cannot be instantiated headlessly.
			}
		}
		result.add("allowed", allowed);
		return result;
	}

	public RocketComponent findById(RocketComponent root, String id) {
		if (id == null || id.isBlank()) {
			return null;
		}
		final UUID wanted;
		try {
			wanted = UUID.fromString(id);
		} catch (IllegalArgumentException e) {
			return null;
		}
		if (wanted.equals(root.getID())) {
			return root;
		}
		for (RocketComponent child : root.getChildren()) {
			RocketComponent found = findById(child, id);
			if (found != null) {
				return found;
			}
		}
		return null;
	}

	public record PropertyChange(String name, Object value) {}

	public record AppliedProperty(String name, String status, Object valueAfter) {}

	public void setProperties(Rocket rocket, String componentId, Map<String, Object> changes) throws Exception {
		if (changes == null || changes.isEmpty()) {
			throw new IllegalArgumentException("At least one property change is required.");
		}
		List<PropertyChange> list = new ArrayList<>(changes.size());
		for (Map.Entry<String, Object> entry : changes.entrySet()) {
			list.add(new PropertyChange(entry.getKey(), entry.getValue()));
		}
		setPropertiesWithReadback(rocket, componentId, list);
	}

	/**
	 * Transactional batch property update: validates and converts every change
	 * before applying, rolls back in reverse on any failure, and re-reads the
	 * live property values from the component after all changes succeed.
	 */
	public List<AppliedProperty> setPropertiesWithReadback(Rocket rocket, String componentId,
			List<PropertyChange> changes) throws Exception {
		RocketComponent component = requireComponent(rocket, componentId);
		if (changes == null || changes.isEmpty()) {
			throw new IllegalArgumentException("At least one property change is required.");
		}

		// Validate and convert the complete batch before changing the design.
		List<PendingSetter> pending = new ArrayList<>();
		for (PropertyChange change : changes) {
			Method setter = findSetter(component, change.name());
			if (setter == null) {
				throw new IllegalArgumentException("Property is not editable: " + change.name());
			}
			Method getter = findGetter(component, change.name(), setter.getParameterTypes()[0]);
			if (getter == null) {
				throw new IllegalArgumentException("Property cannot be transactionally edited: " + change.name());
			}
			Object converted = convertValue(change.value(), setter.getParameterTypes()[0]);
			pending.add(new PendingSetter(change.name(), setter, getter, converted, getter.invoke(component)));
		}
		int applied = 0;
		try {
			for (PendingSetter change : pending) {
				change.method().invoke(component, change.value());
				applied++;
			}
		} catch (Exception failure) {
			for (int i = applied - 1; i >= 0; i--) {
				PendingSetter change = pending.get(i);
				try {
					change.method().invoke(component, change.originalValue());
				} catch (Exception rollbackFailure) {
					failure.addSuppressed(rollbackFailure);
				}
			}
			throw failure;
		}
		List<AppliedProperty> results = new ArrayList<>(pending.size());
		for (PendingSetter change : pending) {
			Object after = change.getter().invoke(component);
			results.add(new AppliedProperty(change.name(), "applied", after));
		}
		return results;
	}

	public RocketComponent addComponent(Rocket rocket, String parentId, String componentType, String name) throws Exception {
		RocketComponent parent = requireComponent(rocket, parentId);
		if (componentType == null || !componentType.matches("[A-Za-z][A-Za-z0-9]*")) {
			throw new IllegalArgumentException("Invalid component type.");
		}
		Class<?> rawClass = Class.forName(COMPONENT_PACKAGE + componentType);
		if (!RocketComponent.class.isAssignableFrom(rawClass) || Modifier.isAbstract(rawClass.getModifiers())) {
			throw new IllegalArgumentException("Unsupported concrete component type: " + componentType);
		}
		Constructor<?> constructor = rawClass.getDeclaredConstructor();
		if (!Modifier.isPublic(constructor.getModifiers())) {
			throw new IllegalArgumentException("Component type cannot be constructed by the agent: " + componentType);
		}
		RocketComponent component = (RocketComponent) constructor.newInstance();
		if (!parent.isCompatible(component)) {
			throw new IllegalArgumentException(componentType + " is not compatible with parent " + parent.getName());
		}
		if (name != null && !name.isBlank()) {
			component.setName(name.trim());
		}
		parent.addChild(component);
		return component;
	}

	public void deleteComponent(Rocket rocket, String componentId) {
		RocketComponent component = requireComponent(rocket, componentId);
		if (component instanceof Rocket || component instanceof AxialStage || component.getParent() == null) {
			throw new IllegalArgumentException("Rocket and stage containers cannot be deleted by the agent.");
		}
		component.getParent().removeChild(component);
	}

	/**
	 * Moves a component to {@code newParentId} (or its current parent when null)
	 * at {@code index}, clamping the index to the target parent's child count.
	 */
	public JsonObject moveComponent(Rocket rocket, String componentId, String newParentId, int index) {
		RocketComponent component = requireComponent(rocket, componentId);
		RocketComponent oldParent = component.getParent();
		if (component instanceof Rocket || component instanceof AxialStage || oldParent == null) {
			throw new IllegalArgumentException("Rocket and stage containers cannot be moved.");
		}
		RocketComponent targetParent = (newParentId == null || newParentId.isBlank())
				? oldParent
				: requireComponent(rocket, newParentId);
		if (targetParent == component || isDescendant(component, targetParent)) {
			throw new IllegalArgumentException("Cannot move a component into itself or one of its descendants.");
		}
		if (!targetParent.isCompatible(component)) {
			throw new IllegalArgumentException(
					component.getClass().getSimpleName() + " is not compatible with parent " + targetParent.getName());
		}

		oldParent.removeChild(component);
		int targetIndex = Math.max(0, Math.min(index, targetParent.getChildCount()));
		targetParent.addChild(component, targetIndex);

		JsonObject result = new JsonObject();
		result.addProperty("component_id", component.getID().toString());
		result.addProperty("parent_id", targetParent.getID().toString());
		result.addProperty("index", targetParent.getChildPosition(component));
		return result;
	}

	private static boolean isDescendant(RocketComponent ancestor, RocketComponent candidate) {
		for (RocketComponent current = candidate; current != null; current = current.getParent()) {
			if (current == ancestor) {
				return true;
			}
		}
		return false;
	}

	/** Creates a valid, conservative single-stage starting point for optimization. */
	public JsonObject createBasicRocket(Rocket rocket) {
		return createBasicRocket(rocket, 0.0);
	}

	public JsonObject createBasicRocket(Rocket rocket, double payloadMassKg) {
		AxialStage stage = null;
		for (RocketComponent child : rocket.getChildren()) {
			if (child instanceof AxialStage axialStage) {
				stage = axialStage;
				break;
			}
		}
		if (stage == null) {
			stage = new AxialStage();
			stage.setName("Sustainer");
			rocket.addChild(stage);
		}

		// Blueprint is intentionally allowed only on an empty stage to avoid duplicating a design.
		if (stage.getChildCount() > 0) {
			throw new IllegalStateException("The selected stage is not empty; inspect and edit the existing design instead.");
		}
		NoseCone nose = new NoseCone();
		nose.setName("Nose cone");
		nose.setLength(0.12);
		nose.setBaseRadiusAutomatic(false);
		nose.setBaseRadius(0.02);
		stage.addChild(nose);

		BodyTube body = new BodyTube();
		body.setName("Main airframe");
		body.setLength(0.45);
		body.setOuterRadius(0.02);
		body.setThickness(0.001);
		stage.addChild(body);

		MassComponent payload = new MassComponent();
		payload.setName("Payload");
		payload.setMassComponentType(MassComponent.MassComponentType.PAYLOAD);
		payload.setLength(0.08);
		payload.setRadius(0.015);
		payload.setComponentMass(Math.max(0.0, payloadMassKg));
		body.addChild(payload);

		TrapezoidFinSet fins = new TrapezoidFinSet();
		fins.setName("Main fins");
		fins.setFinCount(3);
		fins.setRootChord(0.09);
		fins.setTipChord(0.04);
		fins.setHeight(0.06);
		fins.setThickness(0.002);
		fins.setAxialMethod(AxialMethod.BOTTOM);
		fins.setAxialOffset(0);
		body.addChild(fins);

		InnerTube motorTube = new InnerTube();
		motorTube.setName("Motor mount");
		motorTube.setLength(0.12);
		motorTube.setOuterRadius(0.0155);
		motorTube.setThickness(0.00075);
		motorTube.setMotorMount(true);
		motorTube.setAxialMethod(AxialMethod.BOTTOM);
		motorTube.setAxialOffset(0);
		body.addChild(motorTube);

		EngineBlock block = new EngineBlock();
		block.setName("Engine block");
		motorTube.addChild(block);

		Parachute parachute = new Parachute();
		parachute.setName("Main parachute");
		parachute.setDiameter(0.3);
		body.addChild(parachute);

		ShockCord cord = new ShockCord();
		cord.setName("Shock cord");
		cord.setCordLength(1.0);
		body.addChild(cord);

		rocket.enableEvents();
		FlightConfiguration selected = rocket.getSelectedConfiguration();
		selected.update();
		selected.setAllStages();

		return inspectSummary(rocket);
	}

	public JsonArray listMaterials(String type) {
		return listMaterials(type, null, Integer.MAX_VALUE);
	}

	public JsonArray listMaterials(String type, String query, int limit) {
		Material.Type materialType = parseMaterialType(type);
		Database<Material> database = Databases.getDatabase(materialType);
		String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		int max = limit <= 0 ? 50 : limit;
		JsonArray result = new JsonArray();
		for (Material material : database) {
			if (!q.isEmpty()) {
				String name = material.getName() == null ? "" : material.getName().toLowerCase(Locale.ROOT);
				String group = String.valueOf(material.getGroup()).toLowerCase(Locale.ROOT);
				if (!name.contains(q) && !group.contains(q)) {
					continue;
				}
			}
			JsonObject item = new JsonObject();
			item.addProperty("name", material.getName());
			item.addProperty("type", material.getType().name());
			item.addProperty("density", material.getDensity());
			item.addProperty("density_unit", densityUnit(material.getType()));
			item.addProperty("group", String.valueOf(material.getGroup()));
			result.add(item);
			if (result.size() >= max) {
				break;
			}
		}
		return result;
	}

	public void setMaterial(Rocket rocket, String componentId, String materialType, String materialName) throws Exception {
		setMaterialIdempotent(rocket, componentId, materialType, materialName);
	}

	/**
	 * Sets a component's material idempotently. Returns {@code true} if the
	 * material actually changed, or {@code false} if the component already used
	 * that exact material.
	 */
	public boolean setMaterialIdempotent(Rocket rocket, String componentId, String materialType,
			String materialName) throws Exception {
		RocketComponent component = requireComponent(rocket, componentId);
		Material.Type parsedType = parseMaterialType(materialType);
		Material material = Databases.findMaterial(parsedType, materialName);
		if (material == null) {
			throw new IllegalArgumentException("Material not found: " + materialName);
		}
		Method setter;
		try {
			setter = component.getClass().getMethod("setMaterial", Material.class);
		} catch (NoSuchMethodException e) {
			throw new IllegalArgumentException(
					component.getClass().getSimpleName() + " does not support materials.");
		}
		try {
			Method getter = component.getClass().getMethod("getMaterial");
			Object current = getter.invoke(component);
			if (material.equals(current)) {
				return false;
			}
		} catch (NoSuchMethodException ignored) {
			// Proceed to invoke setter directly if no getter is present.
		}
		setter.invoke(component, material);
		return true;
	}

	/** Returns up to {@code max} material names from the database closest to {@code query}. */
	public List<String> nearestMaterials(String materialType, String query, int max) {
		Material.Type parsedType = parseMaterialType(materialType);
		String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		List<String> matches = new ArrayList<>();
		for (Material material : Databases.getDatabase(parsedType)) {
			String name = material.getName();
			if (name != null && (q.isEmpty() || name.toLowerCase(Locale.ROOT).contains(q))) {
				matches.add(name);
				if (matches.size() >= max) {
					break;
				}
			}
		}
		if (matches.isEmpty()) {
			for (Material material : Databases.getDatabase(parsedType)) {
				if (material.getName() != null) {
					matches.add(material.getName());
					if (matches.size() >= max) {
						break;
					}
				}
			}
		}
		return matches;
	}

	/** Launch-state stability of the first simulation that has already been run. */
	private JsonObject simulationLaunchStability(OpenRocketDocument document) {
		for (Simulation simulation : document.getSimulations()) {
			if (!simulation.hasSummaryData()) {
				continue;
			}
			FlightData data = simulation.getSimulatedData();
			if (data.getBranchCount() == 0) {
				continue;
			}
			FlightDataBranch branch = data.getBranch(0);
			if (branch.getLength() == 0) {
				continue;
			}
			JsonObject stability = new JsonObject();
			stability.addProperty("source", "simulation");
			addFinite(stability, "cg_m", branch.getByIndex(FlightDataType.TYPE_CG_LOCATION, 0));
			addFinite(stability, "cp_m", branch.getByIndex(FlightDataType.TYPE_CP_LOCATION, 0));
			addFinite(stability, "calibers", branch.getByIndex(FlightDataType.TYPE_STABILITY, 0));
			return stability;
		}
		return null;
	}

	private static void addFinite(JsonObject target, String key, double value) {
		if (Double.isFinite(value)) {
			target.addProperty(key, value);
		}
	}

	private Summary summarize(RocketComponent component, int depth, int maxDepth, int[] budget) {
		JsonObject result = new JsonObject();
		result.addProperty("id", component.getID().toString());
		result.addProperty("name", component.getName());
		result.addProperty("type", component.getClass().getSimpleName());
		JsonObject all = discoverProperties(component);
		JsonObject key = new JsonObject();
		for (String property : List.of("length", "outerradius", "baseradius", "foreradius", "aftradius",
				"thickness", "mass", "componentmass", "rootchord", "tipchord", "height", "fincount", "diameter")) {
			if (all.has(property)) key.add(property, all.getAsJsonObject(property).get("value"));
		}
		if (key.size() > 0) result.add("key_properties", key);
		if (component.getAllMaterials() != null && !component.getAllMaterials().isEmpty()) {
			addMaterial(result, component);
		}

		budget[0]--;
		boolean truncated = false;
		List<RocketComponent> children = component.getChildren();
		if (!children.isEmpty()) {
			if (depth >= maxDepth || budget[0] <= 0) {
				truncated = true;
			} else {
				JsonArray childArray = new JsonArray();
				for (RocketComponent child : children) {
					if (budget[0] <= 0) {
						truncated = true;
						break;
					}
					Summary summary = summarize(child, depth + 1, maxDepth, budget);
					childArray.add(summary.tree());
					truncated |= summary.truncated();
				}
				result.add("children", childArray);
			}
		}
		return new Summary(result, truncated);
	}

	private void addMaterial(JsonObject target, RocketComponent component) {
		try {
			Method getter = component.getClass().getMethod("getMaterial");
			Object value = getter.invoke(component);
			if (value instanceof Material material) {
				JsonObject json = new JsonObject();
				json.addProperty("name", material.getName());
				json.addProperty("type", material.getType().name());
				json.addProperty("density", material.getDensity());
				json.addProperty("density_unit", densityUnit(material.getType()));
				target.add("material", json);
			}
		} catch (ReflectiveOperationException ignored) {
			// Not every component has material.
		}
	}

	private Method findSetter(RocketComponent component, String requestedProperty) {
		String normalized = normalize(requestedProperty);
		if (isBlocked(normalized)) {
			return null;
		}
		return java.util.Arrays.stream(component.getClass().getMethods())
				.filter(m -> m.getName().startsWith("set") && m.getParameterCount() == 1)
				.filter(m -> normalize(m.getName().substring(3)).equals(normalized))
				.filter(m -> isScalar(m.getParameterTypes()[0]))
				.sorted(Comparator.comparing(Method::toString))
				.findFirst().orElse(null);
	}

	private Method findGetter(RocketComponent component, String requestedProperty, Class<?> expectedType) {
		String normalized = normalize(requestedProperty);
		for (Method method : component.getClass().getMethods()) {
			if (method.getParameterCount() != 0 || Modifier.isStatic(method.getModifiers())) {
				continue;
			}
			String property = getterProperty(method);
			if (property != null && normalize(property).equals(normalized) &&
					wrap(method.getReturnType()).equals(wrap(expectedType))) return method;
		}
		return null;
	}

	private static Class<?> wrap(Class<?> type) {
		if (!type.isPrimitive()) return type;
		if (type == boolean.class) return Boolean.class;
		if (type == double.class) return Double.class;
		if (type == float.class) return Float.class;
		if (type == int.class) return Integer.class;
		if (type == long.class) return Long.class;
		return type;
	}

	private Object convertValue(Object raw, Class<?> target) {
		if (raw == null) {
			throw new IllegalArgumentException("Property value cannot be null.");
		}
		if (target == String.class) return String.valueOf(raw);
		if (target == boolean.class || target == Boolean.class) {
			if (raw instanceof Boolean b) return b;
			String value = String.valueOf(raw);
			if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
				throw new IllegalArgumentException("Expected a boolean value, got: " + raw);
			}
			return Boolean.parseBoolean(value);
		}
		if (target.isEnum()) {
			for (Object value : target.getEnumConstants()) {
				if (((Enum<?>) value).name().equalsIgnoreCase(String.valueOf(raw))) return value;
			}
			throw new IllegalArgumentException("Unknown enum value " + raw + " for " + target.getSimpleName());
		}
		if (Number.class.isAssignableFrom(target) || target.isPrimitive()) {
			double value = raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw));
			if (!Double.isFinite(value)) throw new IllegalArgumentException("Numeric values must be finite.");
			if (target == double.class || target == Double.class) return value;
			if (target == float.class || target == Float.class) return (float) value;
			if (target == int.class || target == Integer.class) return Math.toIntExact(Math.round(value));
			if (target == long.class || target == Long.class) return Math.round(value);
		}
		throw new IllegalArgumentException("Unsupported property type: " + target.getSimpleName());
	}

	public RocketComponent requireComponent(Rocket rocket, String id) {
		RocketComponent component = findById(rocket, id);
		if (component == null) throw new IllegalArgumentException("Component ID not found: " + id);
		return component;
	}

	private static String getterProperty(Method method) {
		String name = method.getName();
		if (name.startsWith("get") && name.length() > 3) return name.substring(3);
		if (name.startsWith("is") && name.length() > 2 &&
				(method.getReturnType() == boolean.class || method.getReturnType() == Boolean.class)) return name.substring(2);
		return null;
	}

	private static boolean isScalar(Class<?> type) {
		return type == String.class || type == boolean.class || type == Boolean.class || type.isEnum() ||
				type == double.class || type == Double.class || type == float.class || type == Float.class ||
				type == int.class || type == Integer.class || type == long.class || type == Long.class;
	}

	private static boolean isBlocked(String property) {
		return BLOCKED_PROPERTIES.contains(normalize(property));
	}

	private static String normalize(String value) {
		return value == null ? "" : value.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
	}

	private static void addScalar(JsonObject object, String key, Object value) {
		if (value instanceof Boolean b) object.addProperty(key, b);
		else if (value instanceof Number n) object.addProperty(key, n);
		else if (value instanceof Enum<?> e) object.addProperty(key, e.name());
		else object.addProperty(key, String.valueOf(value));
	}

	private static String componentPath(RocketComponent component) {
		List<String> path = new ArrayList<>();
		for (RocketComponent current = component; current != null; current = current.getParent()) path.add(0, current.getName());
		return String.join(" / ", path);
	}

	private static Material.Type parseMaterialType(String type) {
		try {
			return Material.Type.valueOf(type.toUpperCase(Locale.ROOT));
		} catch (Exception e) {
			throw new IllegalArgumentException("Material type must be BULK, SURFACE, or LINE.");
		}
	}

	private static String densityUnit(Material.Type type) {
		return switch (type) {
			case BULK, CUSTOM -> "kg/m^3";
			case SURFACE -> "kg/m^2";
			case LINE -> "kg/m";
		};
	}

	private static String unitFor(String property) {
		return UNITS.get(normalize(property));
	}

	private static Map<String, String> createUnits() {
		Map<String, String> units = new LinkedHashMap<>();
		for (String key : List.of("length", "radius", "baseradius", "foreradius", "aftradius", "outerradius",
				"innerradius", "thickness", "height", "rootchord", "tipchord", "sweeplength", "axialoffset",
				"radialoffset", "diameter", "linelength", "cordlength", "packedlength")) units.put(key, "m");
		for (String key : List.of("mass", "overridemass", "componentmass")) units.put(key, "kg");
		for (String key : List.of("angle", "sweepangle", "cantangle", "radialdirection")) units.put(key, "rad");
		return Map.copyOf(units);
	}

	private JsonObject discoverProperties(RocketComponent component) {
		Map<String, Method> getters = new LinkedHashMap<>();
		for (Method method : component.getClass().getMethods()) {
			if (method.getParameterCount() != 0 || Modifier.isStatic(method.getModifiers())) {
				continue;
			}
			String property = getterProperty(method);
			if (property != null && !isBlocked(property) && isScalar(method.getReturnType())) {
				getters.putIfAbsent(property.toLowerCase(Locale.ROOT), method);
			}
		}

		JsonObject result = new JsonObject();
		getters.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
			try {
				Object value = entry.getValue().invoke(component);
				if (value == null || value instanceof Double d && !Double.isFinite(d)) {
					return;
				}
				JsonObject property = new JsonObject();
				addScalar(property, "value", value);
				property.addProperty("type", propertyType(value));
				Method setter = findSetter(component, entry.getKey());
				property.addProperty("editable", setter != null);
				String unit = unitFor(entry.getKey());
				if (unit != null) {
					property.addProperty("unit", unit);
				}
				if (value instanceof Enum<?> enumValue) {
					JsonArray choices = new JsonArray();
					for (Object choice : enumValue.getDeclaringClass().getEnumConstants()) {
						choices.add(((Enum<?>) choice).name());
					}
					property.add("choices", choices);
				}
				result.add(entry.getKey(), property);
			} catch (ReflectiveOperationException ignored) {
				// A component getter may depend on an unavailable configuration. Skip it safely.
			}
		});
		return result;
	}

	private static String propertyType(Object value) {
		if (value instanceof Boolean) {
			return "boolean";
		}
		if (value instanceof Enum<?>) {
			return "enum";
		}
		if (value instanceof Number) {
			return "number";
		}
		return "string";
	}

	private record Summary(JsonObject tree, boolean truncated) {}

	private record PendingSetter(String name, Method method, Method getter, Object value, Object originalValue) {}
}
