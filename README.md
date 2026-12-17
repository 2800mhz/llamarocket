# LlamaRocket

![LlamaRocket interface](llamarocket-ui.png)

LlamaRocket is a headless [Model Context Protocol (MCP)](https://modelcontextprotocol.io/) server and OpenRocket engineering toolkit that gives AI clients structured, deterministic access to OpenRocket's component model, material and motor databases, and 6-DOF flight simulator.

> **Engineering disclaimer:** Simulation results are engineering estimates, not a prediction of actual flight performance.

## Features

- **Headless MCP server (`mcp/`)** over stdio JSON-RPC (20 tools, 3 resources, 2 workflow prompts)
- **OpenRocket desktop GUI (`swing/`)** for inspecting and editing `.ork` designs visually
- **Stable component ID tracking** across edits, moves, and `undo()`
- **Dynamic property discovery** with SI units, types, editability, and enum choices
- **Transactional `set_properties`** with all-or-nothing rollback and live `value_after` read-back
- **Deterministic motor selection (`suggest_motors`)** using physical fit, TWR, impulse-ratio filtering, and read-only simulation ranking on a rocket clone
- **Sandboxed file access** via `--allowed-root` / `LLAMAROCKET_MCP_ALLOWED_ROOTS`
- **Optimistic concurrency control** via per-document locks and `expected_revision`

## Requirements

- Java 17 or newer
- Gradle wrapper (`./gradlew` / `.\gradlew.bat`)

## Running Locally

### MCP Server

Build and install the MCP server launcher:

```powershell
.\gradlew.bat :mcp:installDist
```

Run the server over stdio with an allowed root directory:

```powershell
.\mcp\build\install\mcp\bin\mcp.bat --allowed-root C:\path\to\rockets
```

See [docs/mcp.md](docs/mcp.md) for Claude Desktop, Claude Code, and generic MCP client configuration, plus the full tool reference.

### OpenRocket Desktop GUI

```powershell
.\gradlew.bat :swing:run
```

## Tool Reference Summary

- **Documents**: `new_document`, `open_document`, `save_document`, `close_document`, `get_design`
- **Components & Materials**: `get_component`, `list_component_types`, `list_materials`, `add_component`, `delete_component`, `move_component`, `set_properties`, `set_material`
- **Motors**: `search_motors`, `suggest_motors`, `assign_motor`
- **Simulation**: `list_simulations`, `get_simulation_results`, `set_simulation_conditions`, `run_simulation`

## Limitations

- File operations (`open_document`, `save_document`) are restricted to configured `--allowed-root` directories.
- `suggest_motors` simulates at most 8 candidates per call on a rocket clone.
- Simulation outputs are engineering estimates from OpenRocket's 6-DOF model, not a guarantee of real-world flight behavior.

## Project Structure

- `core/`: OpenRocket simulation core and headless AI tool services (`info.openrocket.core.ai.tools`)
- `mcp/`: Headless MCP stdio server (`info.openrocket.mcp`)
- `swing/`: OpenRocket desktop interface
- `docs/`: Documentation including [docs/mcp.md](docs/mcp.md) and [docs/mcp-design.md](docs/mcp-design.md)

## Code Signing Policy

Free code signing provided by [SignPath.io](https://about.signpath.io/), certificate by [SignPath Foundation](https://signpath.org/).

- Committers and reviewers: [OpenRocket organization members](https://github.com/orgs/openrocket/people)
- Approvers: [OpenRocket organization owners](https://github.com/orgs/openrocket/people?query=role%3Aowner)

OpenRocket does not collect telemetry or upload rocket designs. It makes network requests for user-facing functions such as checking for application and motor-database updates, opening online resources, and submitting a bug report when requested by the user. Update checks can be disabled in the application preferences.
