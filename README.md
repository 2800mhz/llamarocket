# LlamaRocket MCP

**LlamaRocket MCP** is a headless [Model Context Protocol (MCP)](https://modelcontextprotocol.io/) server for [OpenRocket](https://openrocket.info/). It gives AI assistants and MCP clients structured, deterministic access to OpenRocket's rocket component model, material and motor databases, Barrowman stability analysis, and 6-DOF flight simulator over stdio JSON-RPC.

> **Engineering disclaimer:** Simulation results are engineering estimates, not a prediction of actual flight performance.

---

## Why LlamaRocket MCP?

- **20 focused MCP tools** (8 read-only, 12 mutating) covering document lifecycle, component tree inspection/editing, materials, motor selection, and 6-DOF flight simulation.
- **3 MCP resources & 2 guided prompts** (`rocket://{doc_id}/design`, `openrocket://materials`, `openrocket://motors`; `design-for-apogee`, `analyze-design`).
- **SI units everywhere** (`m`, `kg`, `m/s`, `Pa`, `K`, `N·s`), explicitly suffixed in schemas and responses.
- **Stable UUID component IDs** that remain consistent across adds, moves, deletes, and `undo()`.
- **Transactional `set_properties`** with all-or-nothing validation, reverse rollback on failure, and live `value_after` read-back.
- **Deterministic motor pipeline (`suggest_motors`)** that filters the thrust-curve database by physical fit, TWR, and impulse ratio, then ranks top candidates via read-only simulations on a `copyWithOriginalID()` clone.
- **Optimistic concurrency & filesystem sandbox** using per-document locks, `expected_revision` checks, and `--allowed-root` / `LLAMAROCKET_MCP_ALLOWED_ROOTS` path restrictions.

---

## Quick Start

### Requirements

- Java 17 or newer
- Gradle wrapper (`./gradlew` on Linux/macOS, `.\gradlew.bat` on Windows)

### 1. Build the MCP Server

```powershell
.\gradlew.bat :mcp:installDist
```

This creates a standalone launcher at:
- Windows: `mcp\build\install\mcp\bin\mcp.bat`
- Linux / macOS: `mcp/build/install/mcp/bin/mcp`

### 2. Run Over Stdio

```powershell
.\mcp\build\install\mcp\bin\mcp.bat --allowed-root C:\path\to\rockets
```

```bash
./mcp/build/install/mcp/bin/mcp --allowed-root /path/to/rockets
```

### 3. Connect Your MCP Client

#### Claude Desktop (`claude_desktop_config.json`)

```json
{
  "mcpServers": {
    "llamarocket": {
      "command": "C:/path/to/llamarocket/mcp/build/install/mcp/bin/mcp.bat",
      "args": ["--allowed-root", "C:/path/to/rockets"]
    }
  }
}
```

#### Claude Code

```bash
claude mcp add --transport stdio llamarocket -- /path/to/llamarocket/mcp/build/install/mcp/bin/mcp --allowed-root /path/to/rockets
```

See [docs/mcp.md](docs/mcp.md) for full configuration options, environment variables (`LLAMAROCKET_MCP_ALLOWED_ROOTS`), and detailed schemas.

---

## MCP Surface

### Tools (20)

| Category | Tools |
|---|---|
| **Documents** | `new_document`, `open_document`, `save_document`, `close_document`, `get_design` |
| **Components & Materials** | `get_component`, `list_component_types`, `list_materials`, `add_component`, `delete_component`, `move_component`, `set_properties`, `set_material` |
| **Motors** | `search_motors`, `suggest_motors`, `assign_motor` |
| **Simulation** | `list_simulations`, `get_simulation_results`, `set_simulation_conditions`, `run_simulation` |

### Resources & Prompts

- **Resources:** `rocket://{doc_id}/design`, `openrocket://materials`, `openrocket://motors`
- **Prompts:** `design-for-apogee`, `analyze-design`

---

## Development & Verification

Run the MCP test suite and Checkstyle:

```powershell
.\gradlew.bat :mcp:test :mcp:checkstyleMain
```

Run the full project verification:

```powershell
.\gradlew.bat check build dist
```

Launch the OpenRocket desktop GUI (for visual inspection of `.ork` files):

```powershell
.\gradlew.bat :swing:run
```

---

## Project Structure

- `mcp/` — Headless MCP stdio server (`info.openrocket.mcp`)
- `core/` — OpenRocket simulation core and headless AI tool services (`info.openrocket.core.ai.tools`)
- `swing/` — OpenRocket desktop GUI
- `docs/` — Documentation ([docs/mcp.md](docs/mcp.md), [docs/mcp-design.md](docs/mcp-design.md))

---

## Code Signing Policy & Credits

Built on [OpenRocket](https://openrocket.info/).

Free code signing provided by [SignPath.io](https://about.signpath.io/), certificate by [SignPath Foundation](https://signpath.org/).

- Committers and reviewers: [OpenRocket organization members](https://github.com/orgs/openrocket/people)
- Approvers: [OpenRocket organization owners](https://github.com/orgs/openrocket/people?query=role%3Aowner)

OpenRocket does not collect telemetry or upload rocket designs. It makes network requests only for user-facing functions such as checking for application and motor-database updates, opening online resources, and submitting a bug report when requested by the user.
