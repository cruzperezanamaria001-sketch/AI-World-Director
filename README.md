# AI World Director

An AI-driven godlike director for Minecraft Java 1.20.1 using Forge 47.4.10 and Java 17.

The player survives and explores while ChatGPT acts as the world's director. The director observes gameplay, evaluates events, and freely chooses whether to intervene with rewards, challenges, hostile encounters, missions, weather changes, or no action at all.

## Repository layout

- `minecraft-mod/`: Forge mod, Java 17.
- `mcp-plugin/`: hosted MCP server scaffold; OAuth 2.1 and relay integration are not enabled yet.
- `docs/`: architecture, protocol, and development notes.

## Core design

- Mixed operation: periodic observation plus event-driven updates.
- ChatGPT makes the gameplay decisions; the mod only observes and executes validated orders.
- The Forge mod currently exposes a loopback-only authenticated HTTP bridge for local development.
- All Minecraft world mutations run on the server thread.
- Safe defaults and bounded actions; durable deduplication and remote action routing remain planned.
- The director may choose to do nothing. It is not a fixed random-event generator.

## Target environment

- Minecraft Java 1.20.1
- Forge 47.4.10
- Java 17
- Gradle

## Status

The Forge mod contains a working local bridge scaffold with player/world status, recent events, and bounded actions (entity spawn, item reward, time, and weather). The hosted MCP plugin currently returns HTTP 503 for `/mcp` until OAuth 2.1 and the secure relay are implemented. This repository is not yet ready for a remote ChatGPT connection. CI checks the Forge build and MCP plugin TypeScript types.

See [Architecture](docs/ARCHITECTURE.md) and [Protocol](docs/PROTOCOL.md).
