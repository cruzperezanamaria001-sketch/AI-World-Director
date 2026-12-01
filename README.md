# AI World Director

AI World Director is a Minecraft Forge 1.20.1 project where ChatGPT acts as a world director: it observes the world and chooses whether to intervene.

## Repository layout

- `minecraft-mod/`: Forge mod, Java 17, Forge 47.4.10.
- `mcp-plugin/`: hosted MCP server scaffold; OAuth 2.1 and relay integration are not enabled yet.
- `docs/`: architecture, protocol, and development notes.

## Current prototype

The Forge mod exposes a loopback-only development bridge on `127.0.0.1:38765`. It provides player/world snapshots, recent events, and eight bounded actions: spawn entity, give item, set time, set weather, heal player, feed player, safe teleport, and controlled game-mode changes. The bridge also exposes nearby-entity, block-inspection, and online-player endpoints.

The bridge validates JSON requests, limits request size and request rate, uses a local bearer token, tracks world-session IDs, rejects stale-session actions, and deduplicates successful action IDs in memory.

The hosted MCP plugin currently returns HTTP 503 for `/mcp` until OAuth 2.1, MCP Streamable HTTP, and the secure relay are implemented. This repository is not yet ready for a remote ChatGPT connection.

## Target environment

- Minecraft Java 1.20.1
- Minecraft Forge 47.4.10
- Java 17

## Build

From `minecraft-mod/`:

```bash
gradle build --no-daemon
```

The Forge build runs the JUnit 5 event-history tests as part of `gradle build`.

From `mcp-plugin/`:

```bash
npm install
npm run typecheck
npm run build
```

See [Architecture](docs/ARCHITECTURE.md), [Protocol](docs/PROTOCOL.md), [Local bridge testing](docs/LOCAL_BRIDGE_TESTING.md), and [MCP plugin README](mcp-plugin/README.md). A successful GitHub Actions build also publishes the Forge JAR as a 14-day workflow artifact.
