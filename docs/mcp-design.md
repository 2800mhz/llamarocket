# LlamaRocket MCP Server — Design Document (Phase 0)

Status: **reviewed and approved — no code written yet.** Decisions D1–D5 resolved (§12).
This document is the Phase 0 deliverable: findings from reading the current code, the
headless/JPMS check, the MCP Java SDK check, and the full design for Phases 1–5.

---

## 1. Goal and non-goals

**Goal.** Replace the in-process LLM agent loop (custom JSON action protocol, provider
layer, Ollama management, system prompt) with an MCP server that exposes OpenRocket's
component model, material/motor databases and flight simulator as MCP tools. The LLM, the
agent loop and provider selection live in the MCP client (Claude Desktop, Claude Code,
Cursor, …). This repo ships only the server: **no LLM calls, no API keys, no Ollama
management, no telemetry, no outbound network.**

**Non-goals.**
- No changes to physics or the simulator.
- No Streamable HTTP transport in the first release (stdio only; HTTP is an optional
  later add-on).
- No in-GUI MCP client (optional later phase, only after explicit approval).

---

## 2. Phase 0 findings

### 2.1 Code inventory: reusable logic vs. LLM-loop plumbing

#### Reusable → extracted to a plain, LLM-free service layer in `core`
(`info.openrocket.core.ai.tools`, new package, exported from core's `module-info`)

| Logic | Where it lives today | Notes |
|---|---|---|
| Stable component IDs | `RocketComponent.getID()` (assigned once in `RocketComponent` ctor, `RocketComponent.java:1331`) | UUID survives add/delete/move; `OpenRocketDocument` undo snapshots use `rocket.copyWithOriginalID()`, so IDs also survive undo. Lookup by ID only (`LlamaRocketDesignService.findById`), never names. |
| Dynamic property discovery | `LlamaRocketDesignService.discoverProperties()` | Reflective getters → value, `editable`, SI unit (static unit table), enum `choices`. No hardcoded property list. |
| Transactional `set_properties` | `LlamaRocketDesignService.setProperties()` | Validate + type-convert **whole batch first**, then apply; on mid-apply failure restore original values in reverse order. Covered by `LlamaRocketDesignServiceTest`. |
| Component add/delete with compatibility guard | `LlamaRocketDesignService.addComponent/deleteComponent` | Uses OpenRocket's own `parent.isCompatible(...)`; protects `Rocket`/`AxialStage` containers. |
| Move/reorder | `RocketComponent.moveChild(component, index)` (upstream) | Already used by `QwenAgent.addComponent` for nose-cone ordering. |
| Basic-rocket blueprint | `LlamaRocketDesignService.createBasicRocket(rocket, payloadMassKg)` | Becomes the `new_document` template. |
| Material list/select | `LlamaRocketDesignService.listMaterials/setMaterial` over `Databases` | Materials load in a static initializer (headless-safe, no async). |
| Deterministic motor candidate pool | `LlamaRocketMotorSelector` (fit + TWR + impulse-ratio filters, deterministic ordering) | Already LLM-free; moves to `ai.tools` unchanged in Phase 3. |
| Host-side simulation ranking of motor candidates | **`QwenAssistantPanel.optimizeMotorForApogee()` — currently in SWING** | Must be extracted to core: candidate loop, per-candidate simulation, best-by-|apogee−target| selection, trial report. |
| Simulation execution + result extraction | **`QwenAssistantPanel.runSimulation()` — currently in SWING** | Uses only core APIs (`Simulation.simulate()`, `FlightData`, `FlightDataType`, `WarningSet`). Deterministic config: fixed random seed, `WindModelType.AVERAGE` with σ=0. Extract as `tools.SimulationService`. |
| Motor assignment | `QwenAgent.assignMotor()` (flight-configuration handling, ejection delay parsing, `config.update()`, motor-change event) | Move into `tools.MotorService`, adding mount-fit validation and idempotency (see §7). |
| Summary/detail JSON shapes | `LlamaRocketDesignService.inspectSummary/inspectComponent` | Keep the compact-by-default shape; add depth/subtree caps for `get_design`. |

#### LLM-loop plumbing → removed (Phase 4)

| What | Where | Why removable |
|---|---|---|
| Custom one-JSON-action-per-turn protocol, `parseAction` (`` / ```json / brace scraping), retry fallbacks | `core/.../ai/QwenAgent.java` | Replaced by MCP tool calls validated by the client. |
| Provider layer (Ollama/OpenRouter/NVIDIA/MiniMax/OpenAI-compatible), HTTP streaming clients, API-key handling | `QwenAgent` | Provider selection belongs to the MCP client. |
| Ollama process launcher, health checks, `ollama pull`, model listing | `QwenAgent` | Explicitly out of scope for the server. |
| Message history, pruning, streaming callbacks, `<thinking>` extraction | `QwenAgent` | The client owns conversation state. |
| `logSession()` — writes agent traces to `~/llamarocket-sessions/*.jsonl` | `QwenAgent` | Telemetry-ish; removed with the loop. |
| Name-based legacy actions (`modifyComponent`, `addComponent` by name, `findComponentByName`, `isSupportedComponentType` switch) | `QwenAgent` | Superseded by ID-based tools with dynamic type discovery. |
| System prompt + `%MOTORS%` injection | `core/src/main/resources/ai/system_prompt.txt` | Workflow guidance moves into 1–2 MCP prompts (§6), rest into tool descriptions. |
| Chat panel, Turkish/English heuristics, action dispatch, direct-report builder, motor-opt UI loop | `swing/.../QwenAssistantPanel.java` (wired in `BasicFrame.java:272`) | Phase 4 removes it (see §9, decision D3). |
| `LlamaRocketAgent` (thin subclass) | `core/.../ai/LlamaRocketAgent.java` | Removed with the loop. |
| `LlamaRocketDesignService` itself | becomes a thin delegate in Phase 1, deleted in Phase 4 (its test migrates to `ai.tools`). | |
| Fork field `qwenChatHistory` + accessors in `OpenRocketDocument` | fork edit inside an upstream file | Phase 4: remove (restores the file closer to upstream, *reducing* future merge conflicts). |

`bridge/` contains an independent legacy Python agent (`bridge/qwen_agent.py`) that does
not reference the Java `ai` package. Untouched.

### 2.2 Headless core bootstrap — verified path and blockers

The codebase already supports headless use; components, motor DB and material DB live in
`core` (nothing required is in `swing`).

Bootstrap sequence for the server:

1. `OpenRocketCore.initialize()` — creates the Guice injector (`CoreModule` +
   `PluginModule`), registers it in `Application`, calls `startLoader()`.
   Used by existing tests (`LlamaRocketDesignServiceTest`, `OpenRocketCoreTest`).
2. `Application.getMotorSetDatabase()` — `CoreMotorDatabaseProvider` calls
   `loader.blockUntilLoaded()` on first injection, so this **blocks until the motor
   database is ready** (bundled `initial_motors.db` → copied to the user motor-library
   dir by `MotorDatabaseInitializer`, then loaded from SQLite). Same pattern for
   component presets via `CoreComponentPresetDatabaseProvider`.
3. Materials: `Databases` static initializer (requires the injector to be set first —
   `initialize()` guarantees that).
4. Simulations: `Simulation.simulate()` runs headless — already exercised by
   `core` tests (`SimulationTest`, `OpenRocketCoreTest`, …).

**Blockers / findings:**

| Item | Status |
|---|---|
| Guice/bootstrap headless | ✅ No blocker; `OpenRocketCore.initialize()` exists for exactly this. |
| Motor DB async load | ✅ No blocker; first injection blocks until loaded. |
| Material DB | ✅ No blocker; synchronous static init. |
| `Application.getExceptionHandler()` is null unless set | ✅ Not used on the headless paths we take (tests run simulations without it). Server sets a stderr-logging handler defensively. |
| AWT in `core` (`requires java.desktop`) | ⚠️ Run the server with `-Djava.awt.headless=true`. Color/font classes are fine headless; existing headless tests pass. |
| File writes outside allowed roots | ⚠️ `MotorDatabaseInitializer` copies `motors.db` into OpenRocket's standard motor-library directory on startup (normal OpenRocket behavior, local only). This is bootstrap, not tool surface. Documented; `-Dopenrocket.bypass.motors` skips it but empties the motor DB (not recommended). |
| Network | ✅ None observed in core bootstrap: preset loading, motor loading and simulation are all local. The server never calls update-check or any HTTP code (those live in swing). Enforced by construction: no HTTP classes in `mcp/`. |
| JPMS | ✅ Feasible — see §2.4. One `exports` line must be added to core's `module-info.java`. |

### 2.3 MCP Java SDK — current version and API (checked, not from memory)

Sources: Maven Central metadata, published JAR/POM inspection, official docs
(java.sdk.modelcontextprotocol.io), and a **local experiment** (see §2.4).

- **Latest release: `io.modelcontextprotocol.sdk:mcp:2.2.1`** (published 2026-12-10;
  version list verified from `repo1.maven.org` metadata). Java 17+ ✅.
- Artifacts: `mcp` = bundle of `mcp-core` + `mcp-json-jackson3` (Jackson 3,
  `tools.jackson.core:jackson-databind:3.2.1` resolved). Transitives: `reactor-core
  3.9.0`, `slf4j-api 2.0.20`, `jackson-annotations`, `jspecify`, `com.networknt:
  json-schema-validator 3.0.8`. Servlet API is `provided` (unused for stdio).
- Programming model: sync facade over Reactor. We use the **documented classic API**:
  - `StdioServerTransportProvider(McpJsonDefaults.getMapper())` — captures `System.in`/
    `System.out` **at construction** (verified in source).
  - `McpServer.sync(transport).serverInfo(...).capabilities(...).toolCall/tool(...)
    .resources(...).prompts(...).jsonMapper(...).jsonSchemaValidator(...).build()`.
  - Tools: `SyncToolSpecification.builder().tool(Tool.builder(name, inputSchema)
    .description(...).annotations(ToolAnnotations.builder().readOnlyHint(...)
    .destructiveHint(...).idempotentHint(...).openWorldHint(false)…).build())
    .callHandler((exchange, request) -> CallToolResult…)`.
  - `CallToolResult.builder().content(List.of(TextContent)).structuredContent(map)
    .isError(bool)` — **`structuredContent` is supported** ✅.
  - Input validation against the JSON Schema is **on by default**; schemas are validated
    against JSON Schema 2020-12 at build time. Malformed schemas are rejected.
  - Resources: `McpServerFeatures.SyncResourceSpecification(Resource.builder(uri, name)…,
    readHandler)` + `ResourceTemplate` for `rocket://{doc_id}/design`.
  - Prompts: `McpServerFeatures.SyncPromptSpecification(Prompt.builder(name, desc)
    .arguments(...)…, handler)`.
  - Client for tests: `McpClient.sync(StdioClientTransport(ServerParameters.builder(cmd)
    .args(...), mapper))` — spawns a real child JVM over stdio.
- There is also an undocumented `io.modelcontextprotocol.modern.*` package in 2.2.1;
  we deliberately use the documented `io.modelcontextprotocol.server/client/spec` API.

### 2.4 JPMS check — experiment results

Facts:
- `core` is `open module info.openrocket.core` (exports everything relevant:
  `document`, `simulation`, `rocketcomponent`, `file.*`, `startup`, `database`, … and the
  fork's own `info.openrocket.core.ai`). `swing` has its own `module-info`.
- The build applies `org.javamodularity.moduleplugin` 2.0.0 to all subprojects with
  `modularity.inferModulePath = false`, `standardJavaRelease(17)`, plus the Windows
  classpath/argfile workaround. `core` already uses `org.gradlex.extra-java-module-info`.
- **The MCP SDK has no `module-info.class` in `mcp-core`/`mcp-json-jackson3`**, but:
  - the `mcp` bundle jar **is** a real module (`io.modelcontextprotocol.sdk.mcp`) that
    `requires` `io.modelcontextprotocol.sdk.mcp.core`,
    `io.modelcontextprotocol.sdk.mcp.json.jackson3`, `com.networknt.schema`, `org.slf4j`,
    `tools.jackson.databind`;
  - `mcp-core` and `mcp-json-jackson3` carry stable `Automatic-Module-Name`s;
    reactor/reactive-streams likewise; Jackson 3, jspecify, snakeyaml, slf4j, itu and
    json-schema-validator ship real module descriptors.

**Experiment run in this workspace** (JDK 21 `javac`/`java`, all 14 transitive jars on
`--module-path`, a test module with `module-info.java` requiring the SDK bundle):
`McpJsonDefaults.getMapper()` → `JacksonMcpJsonMapper` ✅ and
`McpJsonDefaults.getSchemaValidator()` → `DefaultJsonSchemaValidator` ✅.
The SDK's ServiceLoader-based JSON binding **works on the module path** (it failed only
until the transitive modules were declared `requires`; `com.ethlo.time` was the one
non-obvious module name).

**Conclusion: no blocker.** The `mcp/` module gets a proper `module-info.java`
(`module info.openrocket.mcp`), following the codebase's JPMS conventions.

Required edits to existing files (both minimal, reported per working rules):
1. `core/src/main/java/module-info.java`: add **one line**
   `exports info.openrocket.core.ai.tools;` directly below the fork's existing
   `exports info.openrocket.core.ai;` line (adjacent to an already-fork-owned line →
   minimal upstream merge conflict surface).
2. `settings.gradle`: `include ':mcp'`.

If the Gradle module plugin trips over a transitive JAR without a module name, the fix is
`extra-java-module-info { automaticModule(...) }` in `mcp/build.gradle` (plugin already in
use in `core/build.gradle`) — fallback noted in Risks (R2).

---

## 3. Architecture

### 3.1 Module layout

```
settings.gradle            += include ':mcp'

core/                      (unchanged upstream code + new package only)
  info.openrocket.core.ai.tools        NEW — LLM-free service layer, exported
      DesignService        component tree, dynamic properties, transactional
                           set_properties, add/delete/move, blueprint template
      ComponentCatalog     concrete component types legal under a parent (dynamic)
      MaterialService      list/search/select materials (BULK|SURFACE|LINE)
      MotorService         search, mount-fit validation, assign (idempotent),
                           deterministic suggest pipeline (wraps MotorSelector)
      MotorSelector        (moved from ai.LlamaRocketMotorSelector in Phase 3)
      SimulationService    run simulation, extract results, conditions, templates
                           (moved from QwenAssistantPanel in Phase 1)
  info.openrocket.core.ai               legacy (delegate in Phase 1, deleted Phase 4)

mcp/                       NEW Gradle subproject — depends on :core only, never :swing
  info.openrocket.mcp
      McpMain              entry point (stdio): args, bootstrap, logback/stdout hygiene
      ServerConfig         allowed roots, limits, seed (CLI args / env vars)
      DocumentStore        doc_id → {OpenRocketDocument, revision, path, dirty}
      ToolSchemas          JSON Schema maps (2020-12), shared enums/units
      ToolResults          structuredContent + one-line text summary helpers
      ToolErrors           error codes → isError results with "what to do next"
      tools/*Handler       20 thin adapters: parse args → service call → result
      Resources/           design resource template, materials, motor-db metadata
      Prompts/             2 short workflow prompts
  module-info.java         module info.openrocket.mcp
  src/main/resources/logback.xml    → System.err (stdout is the protocol channel!)
```

Rules:
- `mcp/` never imports swing, never contains physics, never performs HTTP.
- Handlers are thin: all behavior lives in `core.ai.tools` so the (legacy, for now)
  Swing assistant and any future GUI can call the same service layer.
- **Stdout hygiene**: construct `StdioServerTransportProvider` first (it captures the
  real `System.out`), then redirect `System.setOut` to `System.err` so any stray
  `println` from core code cannot corrupt the JSON-RPC stream. `logback.xml` in `mcp/`
  targets `System.err`. No logging to stdout, ever.

### 3.2 Data flow

```
MCP client (Claude / Cursor / …)
   │ stdio: newline-delimited JSON-RPC
   ▼
McpMain → McpServer.sync(StdioServerTransportProvider)
   ▼ tool call
XxxHandler (mcp)  ── validates doc_id/revision, path policy, schema
   ▼
core.ai.tools.*Service (no JSON-RPC, no LLM, no Swing)
   ▼
OpenRocket core: Rocket / OpenRocketDocument / Databases / Simulation
```

---

## 4. Session model

- **One server process = one MCP session = one document store.** Documents are keyed by
  short, model-friendly ids: `doc-1`, `doc-2`, … (monotonic per process).
- **Revision.** Every document carries a `long revision`, starting at `0`. Every
  successful design mutation increments it by 1 (file saves do **not** bump the design
  revision — only design mutations do). Every tool response includes the current
  `revision`.
- **Optimistic concurrency.** Every mutating tool accepts an optional
  `expected_revision` (integer). If present and ≠ current revision, the tool fails with
  `REVISION_MISMATCH` and makes **no change**; the error carries `current_revision` so
  the model can re-read and retry. If omitted, the call proceeds (keeps small models
  usable).
- **Concurrency.** The SDK may dispatch calls concurrently; each document's mutations
  are serialized on a per-document lock so `revision` stays atomic.
- **File access policy.**
  - Allowed roots: repeatable CLI arg `--allowed-root <dir>` and/or env
    `LLAMAROCKET_MCP_ALLOWED_ROOTS` (`File.pathSeparator`-separated). Default: the
    process working directory.
  - `open_document` / `save_document` resolve the path (`toRealPath()`), normalize, and
    require it to start with one allowed root; otherwise `PATH_NOT_ALLOWED`.
  - `save_document` appends `.ork` when no extension is given.
  - No other file access and **no network** anywhere in `mcp/`.
- **Dirty tracking.** `close_document` with unsaved changes requires `discard: true`,
  otherwise it fails with an actionable error (`save_document` first).

Document tools:

| Tool | Input | Output |
|---|---|---|
| `new_document` | `template: "basic"\|"empty"` (default `basic`), `payload_mass_kg?: number ≥ 0` | `doc_id`, `revision`, compact design summary (replaces `create_basic_rocket`) |
| `open_document` | `path: string` | `doc_id`, `revision`, file name, component count, load warnings |
| `save_document` | `doc_id`, `path?: string` (default: the path it was opened/created with) | `path`, `revision` (unchanged), bytes written |
| `close_document` | `doc_id`, `discard?: bool` | `{closed: true}` |

---

## 5. Tool surface (20 tools — the agreed 15–20 ceiling)

Conventions for **all** schemas:
- `type: "object"`, all lengths/masses/etc. in **SI** and suffixed in the property name
  (`_m`, `_kg`, `_ms`→`_m_s`, `_pa`, `_k`) and repeated in the description.
- Enums are explicit `"enum": [...]` with the exact accepted strings.
- Every mutating tool: `doc_id` (except `new_document`/`open_document`),
  `expected_revision?: integer`.
- Every response: `content = [one-line text summary]`, `structuredContent = {…json…}`
  including `doc_id` and `revision` where applicable.
- `openWorldHint: false` on every tool (local files + local simulation only).

### 5.1 Read-only tools (`readOnlyHint: true`)

| Tool | Params (type, unit) | Returns (structuredContent, abbreviated) |
|---|---|---|
| `get_design` | `doc_id`, `component_id?: string` (subtree root), `depth?: int` default 6, max 12 | `{doc_id, revision, name, units:"SI", rocket:{tree}, totals:{mass_kg, cg_m}, stability:{calibers, cg_m, cp_m, caliber_m, source:"computed"\|"simulation"}, motors:[{mount_id, designation}], simulations:[{id, name, status, apogee_m?}], truncated:bool}` |

| `get_component` | `doc_id`, `component_id` | `{id, name, type, parent_id, path, properties:{name:{value, unit?, editable, type:"number"\|"string"\|"boolean"\|"enum", choices?:[...]}}, material?, motor?}` — discovered dynamically from the live component; **value is re-read from the component**, see §5.3 |
| `list_component_types` | `doc_id`, `parent_id?: string` (default: rocket root) | `{parent:{id,type}, allowed:[{type, summary}]}` — each candidate instantiated and checked with the parent's real `isCompatible(...)`; never a hardcoded list |
| `list_materials` | `category: "BULK"\|"SURFACE"\|"LINE"`, `query?: string` (case-insensitive substring), `limit?: int` default 50, max 200 | `{category, count, materials:[{name, density, density_unit:"kg/m^3"\|"kg/m^2"\|"kg/m", group}]}` |
| `search_motors` | `query?: string` (designation/manufacturer substring), `impulse_class?: "A"\|"B"\|"C"\|"D"\|"E"\|"F"\|"G"\|"H"\|"I"\|"J"\|"K"\|"L"\|"M"\|"N"\|"O"`, `diameter_m?: number`, `diameter_tolerance_m?: 0.0005`, `length_max_m?: number`, `limit?: int` default 30, max 100 | `{count, motors:[{designation, total_impulse_ns, avg_thrust_n, max_thrust_n, diameter_m, length_m, launch_mass_kg, burn_time_s, manufacturer}]}` |
| `suggest_motors` | `doc_id`, `mount_component_id?: string` (default: first motor mount), `target_apogee_m?: number`, `max_results?: int` default 5, max 8 | `{mount_id, target_apogee_m?, pool:{database, physical_fit, twr_pass, impulse_ratio_pass}, candidates:[{rank, designation, fits:bool, simulated_apogee_m?, abs_error_m?, avg_twr, impulse_ratio_ns_per_kg, total_impulse_ns, score}], method:"fit+TWR+impulse-ratio filter, then host-side simulation on a rocket copy", disclaimer}` — **read-only**: candidates are simulated on a `rocket.copyWithOriginalID()` clone; the document is never touched |
| `list_simulations` | `doc_id` | `{simulations:[{id, name, status:"never"\|"simulated"\|"outdated", flight_configuration}]}` |
| `get_simulation_results` | `doc_id`, `simulation_id?: string` (default: first) | `{id, name, apogee_m, time_to_apogee_s, flight_time_s, max_velocity_m_s, max_acceleration_m_s2, max_mach, launch_rod_velocity_m_s, deployment_velocity_m_s, ground_hit_velocity_m_s, launch:{mass_kg, cg_m, cp_m, stability_calibers}, warnings:[...], disclaimer}` |

Stability in `get_design` is computed **without a simulation**, headless, from core APIs
only (verified against `RocketInfoContextHelper` — the Swing helper is just a caller of
these):
`cg = MassCalculator.calculateLaunch(configuration).getCM()`,
`cp = rocket.getAerodynamicCalculator().getCP(configuration, conditions, warnings)`
(plus `checkGeometry` first), `caliber = CaliberUnit.calculateCaliber(configuration)`,
`calibers = (cp.x − cg.x) / caliber`. When a simulation has already run, the launch
values from `FlightDataType.TYPE_STABILITY/CP_LOCATION/CG_LOCATION` are preferred and
`source:"simulation"` is reported.

### 5.2 Mutating tools (`readOnlyHint: false`)

| Tool | Params | Notes / annotations |
|---|---|---|
| `new_document` | `template`, `payload_mass_kg?` | creates doc (§4) |
| `open_document` | `path` | §4 |
| `save_document` | `doc_id`, `path?` | `idempotentHint: true` |
| `close_document` | `doc_id`, `discard?` | §4 |
| `add_component` | `doc_id`, `parent_id`, `type`, `name?`, `expected_revision?` | `type` validated by instantiating the concrete class from `info.openrocket.core.rocketcomponent` **and** `parent.isCompatible(...)`; error lists `list_component_types` output as next step |
| `delete_component` | `doc_id`, `component_id`, `expected_revision?` | `destructiveHint: true`; refuses `Rocket`/`AxialStage`/root with pointer to valid targets |
| `move_component` | `doc_id`, `component_id`, `new_parent_id?` (default: same parent), `index: int ≥ 0`, `expected_revision?` | reorder within parent and/or reparent; reparent requires `isCompatible`; index clamped to child count |
| `set_properties` | `doc_id`, `component_id`, `changes: [{name, value}]`, `expected_revision?` | **transactional**: validate+convert all → apply all → on any failure restore applied values in reverse → return per-change `{name, status:"applied", value_after}`. See §5.3 |
| `set_material` | `doc_id`, `component_id`, `target: "bulk"\|"surface"\|"line"`, `material: string`, `expected_revision?` | `idempotentHint: true`; exact name from `list_materials`, else error lists nearest matches |
| `assign_motor` | `doc_id`, `component_id` (must be a `MotorMount`), `motor: string` (designation like `C6-5`), `config_id?` (default: selected configuration), `expected_revision?` | `idempotentHint: true`: same motor already assigned → `{status:"already_assigned"}`, no revision bump. Rejects motors that don't fit the mount with the measured reason (diameter/length vs. mount) + suggestion to call `search_motors(diameter_m=…)` |
| `set_simulation_conditions` | `doc_id`, `simulation_id?`, `conditions: {…}`, `expected_revision?` | conditions (all optional, SI + explicit units): `launch_rod_length_m`, `launch_rod_angle_deg` (−90…90), `launch_rod_direction_deg`, `launch_altitude_m`, `launch_temperature_k`, `launch_pressure_pa`, `wind_model: "AVERAGE"\|"MULTI_LEVEL"`, `wind_speed_m_s`, `wind_direction_deg`, `wind_deviation_m_s`, `gravity_model: "WGS"\|"CONSTANT"`, `constant_gravity_m_s2`, `max_flight_time_s`, `random_seed: int` |
| `run_simulation` | `doc_id`, `simulation_id?`, `expected_revision?` | runs the selected simulation with the deterministic defaults (fixed seed, calm-average wind unless overridden) → returns the `get_simulation_results` payload; bumps revision (results are document state); `SimulationException` → `SIMULATION_FAILED` error with the message and a next step |

**Total: 8 read-only + 12 mutating = 20 tools.** (If a smaller surface is ever wanted,
`list_simulations` folds into `get_simulation_results` — decision D4.)

### 5.3 `set_properties` details and two honest deviations

Batch flow:
1. Resolve component by ID (never by name).
2. For each change: find setter+getter by reflective property name (existing logic,
   blocked properties excluded), convert the JSON value to the setter's type (numbers,
   booleans case-insensitive, enums by name with "nearest match" suggestion on failure).
3. If **any** change fails validation → nothing is applied; error lists every invalid
   change with valid alternatives.
4. Apply in order; if a setter throws mid-apply → restore already-applied values in
   reverse order (existing tested logic), then return `INTERNAL`-style error.
5. **Read each property back after writing** and return `value_after`.

Deviation D1 — *“allowed range”* (brief §get_component): OpenRocket's bean setters do
not expose min/max ranges (several setters silently clamp instead). Statically
advertising ranges we cannot verify would be worse than none. Proposal: return ranges
only where genuinely discoverable (enum choices, booleans), always return `value_after`
so the model sees clamping, and surface validation failures as errors with accepted
values. A curated range table for the ~20 most-used properties can be added later if
wanted.

Deviation D2 — *“roll back … use OpenRocket's undo mechanism”* (brief §set_properties):
`OpenRocketDocument` undo works by snapshotting the **entire rocket**
(`rocket.copyWithOriginalID()`) per undo position, with non-nestable
`startUndo/stopUndo` semantics — heavyweight and awkward as an in-batch rollback
mechanism. The existing service already implements precise validate-first + targeted
value restore (and `undo()` reloads via `rocket.loadFrom(...)`, preserving component
IDs). Proposal: **keep targeted restore for in-batch atomicity** *and* additionally call
`document.addUndoPosition("tool name")` before each mutating batch, so the whole
operation is one undoable step for a GUI user. This satisfies “all-or-none, roll back on
failure” and still uses OpenRocket's undo mechanism where it fits. *(Approved — D2.)*

---

## 6. Resources and prompts

**Resources** (capability `resources`):
- `rocket://{doc_id}/design` — **resource template**; full compact design JSON (same
  shape as `get_design`, capped), mimeType `application/json`.
- `openrocket://materials` — static; material DB metadata (counts per category, group
  list), `application/json`.
- `openrocket://motors` — static; motor DB metadata (count, impulse-class histogram,
  diameter histogram), `application/json`.

**Prompts** (kept short — they inherit the workflow guidance from `system_prompt.txt`):
1. `design-for-apogee` — args `target_apogee_m` (required), `payload_mass_kg?`.
   One screen: create `new_document` → inspect → tune structure for stability →
   `suggest_motors` → `assign_motor` best candidate → `run_simulation` → adjust once →
   report; *do not guess motor IDs, do not oscillate; simulation = estimate, not proof*.
2. `analyze-design` — args `doc_id`. Read-only workflow: `get_design` →
   `get_component` for hot spots → `list_simulations`/`get_simulation_results` →
   engineering report in the user's language; do not mutate.

Everything else from the old system prompt (never invent IDs/units, read before write,
one useful step at a time, warnings ≠ failure) moves into individual tool descriptions
where the model actually sees it.

---

## 7. Motor selection pipeline (deterministic, host-side)

`suggest_motors` = the pipeline that exists today, moved out of Swing:

1. **Candidate pool** — `MotorSelector` (ex-`LlamaRocketMotorSelector`): physical fit
   (motor diameter ≤ mount diameter + 0.5 mm; length ≤ mount length + overhang + 15 mm;
   positive impulse ≥ 1 N·s), thrust-to-weight (avg TWR ≥ 2 or max TWR ≥ 5), impulse
   ratio window around `1.35·√(2·g·h_target)` (×0.45…×2.4), deduplicated by
   designation, deterministic sort (score, then designation). The response reports the
   funnel counts (`database → physical_fit → twr_pass → impulse_ratio_pass`) so the
   model can ask for a bigger mount when the pool is empty.
2. **Host-side simulation ranking** — for each of the top ≤8 candidates: clone the
   rocket (`copyWithOriginalID()`), assign the motor, run the deterministic simulation
   (fixed seed, calm wind), record apogee. Rank by |apogee − target| when a target is
   given, otherwise by score/TWR. Trial table is returned.
3. The **LLM chooses from the ranked list**; it never invents IDs. `assign_motor`
   re-validates fit on the real document (defense in depth) and is idempotent.

---

## 8. Error model

Tool handlers never throw raw exceptions. Failures return
`CallToolResult(isError=true)` with:

- **text content** (what the model reads):  
  `ERROR REVISION_MISMATCH: document doc-2 is at revision 7, you passed 5. NEXT: call get_design(doc_id="doc-2") and retry with expected_revision=7 (or omit expected_revision).`
- **structuredContent**: `{"error": {"code": "...", "message": "...", "next": "...",
  ...context fields (current_revision, valid_values, nearest, mount_capacity…)} }`

Error codes (closed set): `UNKNOWN_DOC`, `REVISION_MISMATCH`, `COMPONENT_NOT_FOUND`,
`PARENT_NOT_FOUND`, `INVALID_PROPERTY`, `INVALID_VALUE`, `INCOMPATIBLE_PARENT`,
`MOTOR_NOT_FOUND`, `MOTOR_DOES_NOT_FIT`, `NOT_A_MOUNT`, `MATERIAL_NOT_FOUND`,
`PATH_NOT_ALLOWED`, `FILE_NOT_FOUND`, `UNSAVED_CHANGES`, `SIMULATION_FAILED`,
`NO_SIMULATION`, `DB_NOT_READY`, `BAD_ARGUMENT`, `INTERNAL`.

Rules: always name valid values or nearest alternatives; always say which tool to call
next; never include stack traces (full stack → stderr log only). `INTERNAL` messages
are generic ("unexpected failure, see server log").

---

## 9. Migration plan (one commit per phase)

**Phase 1 — service layer + headless bootstrap + minimal server (E2E over stdio).**
- Create `core` package `info.openrocket.core.ai.tools`: move `LlamaRocketDesignService`
  logic into `DesignService`; extract `SimulationService` from
  `QwenAssistantPanel.runSimulation/configureDeterministicAiSimulation` (swing now calls
  the service); `LlamaRocketDesignService` becomes a delegate so its test keeps passing.
- Add `exports info.openrocket.core.ai.tools;` to core `module-info`.
- New `mcp/` module: `McpMain`, `ServerConfig`, `DocumentStore`, stdout/logback hygiene,
  `module-info.java`, `settings.gradle` include.
- Tools: `new_document`, `open_document`, `save_document`, `close_document`,
  `get_design`, `run_simulation` (+ `list_simulations` since it falls out free).
- Integration test: SDK client spawning the server over stdio, initialize → new_document
  → run_simulation.
- Commit: `feat(mcp): headless MCP server skeleton with document tools and simulation`.

**Phase 2 — full tool surface, transactions, revisioning, errors.**
- Remaining tools; `set_properties` transaction + `value_after`; `expected_revision`
  everywhere; per-doc locks; error catalog; `list_component_types`; resources +
  prompts; unit tests per handler.
- Commit: `feat(mcp): complete tool surface with transactional edits and revisions`.

**Phase 3 — deterministic motor pipeline.**
- Move `LlamaRocketMotorSelector` → `ai.tools.MotorSelector` (update its test),
  extract the Swing trial loop into `MotorService.suggestMotors` (clone-based,
  read-only), add `search_motors`, `assign_motor` fit validation + idempotency.
- Commit: `feat(mcp): deterministic suggest_motors with host-side simulation ranking`.

**Phase 4 — remove the in-process loop.**
- Delete `QwenAgent`, `LlamaRocketAgent`, `system_prompt.txt`, `LlamaRocketDesignService`
  (+ migrate its test to `ai.tools.DesignServiceTest`), provider/Ollama code,
  `logSession`, the fork's `qwenChatHistory` field in `OpenRocketDocument`.
- **Swing assistant: remove** `QwenAssistantPanel` + its `BasicFrame` wiring (decision
  D3, approved). It cannot talk to any model without the provider layer; keeping a dead
  chat box would mislead users. Turning it into a thin MCP client is the *optional later*
  phase and requires explicit approval.
- Gate: `./gradlew core:compileJava swing:compileJava` + full `core:test swing:test`.
- Commit: `refactor!: remove embedded LLM agent loop in favor of MCP server`.

**Phase 5 — docs.**
- `docs/mcp.md` (run instructions, client configs: Claude Desktop `mcpServers` JSON,
  Claude Code `claude mcp add`, generic stdio config, allowed-roots, env vars),
  README rewrite (what it is, how to run, tool reference, limitations, **simulation =
  engineering estimates disclaimer** retained), delete provider/agent sections.
- Commit: `docs: MCP server documentation and README rewrite`.

---

## 10. Testing plan (all required by the brief)

| Test | Layer | What it proves |
|---|---|---|
| Per-tool handler unit tests (one class per handler family) | `mcp` | argument parsing, revision gating, error shaping, `isError` + `next` text |
| `DesignServiceTest` (migrated from `LlamaRocketDesignServiceTest` + new cases) | `core` | property discovery, transactional batch, blueprint, ID-only lookup |
| **Rollback test**: batch `{length: 0.75, bogus: 1}` leaves document byte-identical (same revision, same tree, same values) | `core`/`mcp` | all-or-nothing guarantee |
| **Stable-ID test**: capture all IDs → add → delete → move → IDs of survivors unchanged; IDs survive `undo()` too | `core` | `copyWithOriginalID` contract |
| `MotorSelectorTest` (existing, moved) + `assign_motor` fit/idempotency tests | `core` | pool determinism, mount rejection with reason, no-op reassign |
| **MCP integration test over stdio**: spawn real server JVM via `StdioClientTransport`, initialize, list tools (assert count ≤ 20, read-only flags), call `new_document` → `get_design` → `run_simulation` → close | `mcp` | protocol correctness end to end |
| **E2E convergence test**: scripted sequence `new_document(basic, payload=0.35)` → `set_simulation_conditions` → `suggest_motors(target=300 m)` → `assign_motor(best)` → `run_simulation` → assert \|apogee−300\| ≤ 10 % **and** min stability ≥ 0.5 cal | `mcp` (service-level in `core` + thin MCP-level wrapper) | **the repo has never verified motor-selection convergence**; this closes that gap |
| Regression | all | `./gradlew core:test swing:test` green; `core:compileJava swing:compileJava` green |

Notes: tests run headless (`-Djava.awt.headless=true`); the stdio test reuses the test
JVM's own classpath (the build's manifest-jar workaround makes
`System.getProperty("java.class.path")` directly spawnable — verified reasoning, worst
case we pass the runtime classpath as a system property from Gradle).

---

## 11. Risks and mitigations

| # | Risk | Mitigation |
|---|---|---|
| R1 | **Stdout corruption**: any `System.out` write (core, deps, stray println) breaks the JSON-RPC stream | transport captures real stdout at construction → then `System.setOut(System.err)`; `logback.xml` → stderr; no println in server code; integration test would catch violations |
| R2 | Gradle module plugin chokes on a transitive JAR without module name | `extra-java-module-info { automaticModule(...) }` in `mcp/build.gradle` (pattern already used in core); ultimate fallback: drop `module-info` from `mcp/` only (classpath mode) — the §2.4 experiment shows SDK works both ways |
| R3 | `suggest_motors` runtime (≤8 × full simulation) blocks a tool call | hard cap 8 candidates, deterministic cheap filters first, per-call time budget reported in the response; client-side tool timeout is the backstop |
| R4 | Small models overwhelmed by output | hard caps: `get_design` depth/node budget + `truncated` flag, `list_*` limits, one-line summaries, ≤ 20 tools |
| R5 | Revision races under concurrent tool calls | per-document lock; revisions only mutate under the lock |
| R6 | Motor DB still loading at first call | first `getMotorSetDatabase()` blocks by design; `DB_NOT_READY` error as belt-and-braces |
| R7 | Silent clamping by setters misleads the model | `value_after` read-back on every mutation result |
| R8 | Undo snapshot memory growth on large sessions | undo positions only per tool mutation; document already caps undo depth (`UNDO_LEVELS`) |
| R9 | Upstream merge conflicts | all new code in new packages; only two 1-line edits to fork-touched files (`module-info`, `settings.gradle`); no physics/simulator edits |
| R10 | License/notice obligations for the MIT-licensed SDK in distributions | shadow/dist tasks already collect third-party notices (`collectThirdPartyLicenses`) — add mcp jar to distribution in Phase 5 |
| R11 | Simulation divergence (weather, seed) in tests | deterministic config (fixed seed, σ=0 wind) — same as the current panel; e2e uses tolerance bands, not exact values |

---

## 12. Decisions (resolved at review — approved)

- **D1 — approved:** `value_after` read-back + enum/boolean choices + error-driven
  feedback instead of advertised numeric ranges for `get_component`. Curated range table
  for the ~20 most-used properties may be added later if wanted.
- **D2 — approved:** targeted validate-first + reverse-order in-batch rollback (existing
  tested logic), **plus** `document.addUndoPosition(...)` before each mutating batch so
  every tool call is a single undo step in a GUI. Document-undo-based rollback rejected
  (full-rocket snapshots, non-nestable).
- **D3 — approved:** remove `QwenAssistantPanel` + its `BasicFrame` wiring in Phase 4.
  GUI-as-MCP-client remains an optional later phase requiring explicit approval.
- **D4 — approved:** keep exactly 20 tools, including `list_simulations` as its own
  tool.
- **D5 — approved:** default allowed root = process working directory when no
  `--allowed-root`/env is given; paths outside any root rejected with an actionable
  `PATH_NOT_ALLOWED` error.
