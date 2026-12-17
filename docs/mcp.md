# LlamaRocket MCP Server

`llamarocket-mcp` exposes OpenRocket's component model, material and motor databases, and 6-DOF flight simulator over the Model Context Protocol (MCP) using stdio JSON-RPC.

> **Engineering disclaimer:** Simulation results are engineering estimates, not a prediction of actual flight performance.

## Requirements

- Java 17 or newer
- Gradle wrapper (`./gradlew` / `.\gradlew.bat`)

## Building & Running

Build the MCP server distribution:

```powershell
.\gradlew.bat :mcp:installDist
```

This creates a standalone launcher at `mcp/build/install/mcp/bin/mcp` (and `mcp.bat` on Windows).

Run directly from the distribution:

```powershell
.\mcp\build\install\mcp\bin\mcp.bat --allowed-root C:\path\to\rockets
```

Or run via Java using the generated classpath file (`mcp/build/mcp-spawn-classpath.txt` after running `:mcp:test`):

```powershell
java -Djava.awt.headless=true -cp "@mcp/build/mcp-spawn-classpath.txt" info.openrocket.mcp.McpMain --allowed-root C:\path\to\rockets
```

## Configuration

### Allowed filesystem roots

`open_document` and `save_document` are sandboxed to configured root directories. Any path outside an allowed root fails with `PATH_NOT_ALLOWED`.

- CLI flag (repeatable): `--allowed-root <dir>` or `--allowed-root=<dir>`
- Environment variable: `LLAMAROCKET_MCP_ALLOWED_ROOTS` (entries separated by `File.pathSeparator`: `;` on Windows, `:` on Linux/macOS)
- Default: current working directory when neither flag nor env var is provided.

### Stdout & logging hygiene

`McpMain` captures `System.in` / `System.out` exclusively for MCP JSON-RPC framing at startup and redirects `System.out` to `System.err` before initializing OpenRocket or SLF4J/Logback (`mcp/src/main/resources/logback.xml` writes to `System.err`).

## Client Configuration

### Claude Desktop (`claude_desktop_config.json`)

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

### Claude Code

```bash
claude mcp add --transport stdio llamarocket -- /path/to/llamarocket/mcp/build/install/mcp/bin/mcp --allowed-root /path/to/rockets
```

### Generic stdio MCP client

- **Command**: `/path/to/llamarocket/mcp/build/install/mcp/bin/mcp` (or `mcp.bat` on Windows)
- **Args**: `["--allowed-root", "/path/to/rockets"]`
- **Env (optional)**: `{"LLAMAROCKET_MCP_ALLOWED_ROOTS": "/path/to/rockets"}`

## Tool Reference (20 tools, SI units)

All lengths, masses, velocities, pressures, and temperatures use SI units (`m`, `kg`, `m/s`, `Pa`, `K`). Every mutating tool (except `new_document` and `open_document`) accepts `expected_revision` for optimistic concurrency control.

### Read-only tools

- `get_design` — Component tree (depth/node capped), launch mass/CG, headless Barrowman or simulation-derived stability, motors, and simulations.
- `get_component` — Live properties (with SI units, types, editability, enum choices), material, and assigned motor for one component.
- `list_component_types` — Concrete OpenRocket component types compatible with a parent via `isCompatible`.
- `list_materials` — Search `BULK`, `SURFACE`, or `LINE` materials by substring.
- `search_motors` — Search the thrust-curve motor database by query, impulse class (`A`–`O`), diameter, and max length.
- `suggest_motors` — Deterministic fit + TWR + impulse-ratio pre-filter followed by read-only simulation on a `copyWithOriginalID()` clone.
- `list_simulations` — List simulations with index-based `simulation_id`, status, and apogee.
- `get_simulation_results` — Read flight metrics, launch state, events, and warnings for a simulation.

### Mutating tools

- `new_document` — Create a `basic` single-stage blueprint or `empty` rocket (`doc_id`, `revision=0`).
- `open_document` — Open `.ork`, `.rkt`, or `.CDX1` inside an allowed root.
- `save_document` — Save as `.ork` inside an allowed root (idempotent, clears dirty state).
- `close_document` — Close an open document (requires `discard=true` if unsaved changes exist).
- `add_component` — Instantiate and attach a compatible child component.
- `delete_component` — Remove a non-stage child component.
- `move_component` — Reorder or reparent a component at a given index.
- `set_properties` — Transactional all-or-nothing batch update with reverse rollback on error and live `value_after` read-back.
- `set_material` — Idempotent material assignment (`bulk`, `surface`, `line`).
- `assign_motor` — Validate physical fit and assign a motor idempotently to a `MotorMount`.
- `set_simulation_conditions` — Configure launch rod, atmosphere, wind, gravity, or random seed in SI units.
- `run_simulation` — Run OpenRocket's 6-DOF simulator with deterministic defaults and return flight metrics.

## Resources & Prompts

### Resources

- `rocket://{doc_id}/design` — Compact design JSON template for an open document.
- `openrocket://materials` — Material database counts and group metadata.
- `openrocket://motors` — Motor database count, impulse-class histogram, and diameter histogram.

### Prompts

- `design-for-apogee` (`target_apogee_m`, `payload_mass_kg?`) — Guided workflow to design a stable rocket for a target apogee.
- `analyze-design` (`doc_id`) — Read-only engineering review workflow.
