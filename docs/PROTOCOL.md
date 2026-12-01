# AI World Director Remote Protocol — Draft v1

## Overview

ChatGPT connects to the hosted custom MCP server at a stable HTTPS URL. The Minecraft mod maintains an outbound authenticated TLS connection to a relay service. The player's PC does not expose a public game-control listener.

## Public MCP endpoint

Example deployment URL:

```text
https://<your-domain>/mcp
```

The endpoint is intended to use MCP Streamable HTTP and OAuth 2.1 Authorization Code with PKCE. The hosted endpoint remains deliberately disabled (HTTP 503) until OAuth, MCP transport, and the secure relay are implemented and tested.

## Authentication boundaries

1. **ChatGPT to MCP:** OAuth 2.1 Authorization Code + PKCE. The MCP server must validate issuer, audience, signature, expiry, and scopes.
2. **Forge mod to relay:** Per-installation device credential or short-lived device token over TLS. This credential is not the ChatGPT OAuth token and is never committed to Git.

Do not reuse the mod's device credential as an OAuth bearer token.

## Current local bridge

The Forge 1.20.1 prototype binds only to `127.0.0.1:38765`.

- `GET /health` — readiness information; no token required.
- `GET /v1/player` — player vitals, position, dimension, game mode, armor, experience, inventory, and offhand.
- `GET /v1/world` — session ID, world/day time, weather, difficulty, spawn point, border size, and online player count.
- `GET /v1/events?limit=50` — recent event history; limit is clamped to 1–200.
- `GET /v1/entities?radius=24&limit=50` — nearby entities in the active player's dimension, sorted nearest-first; radius is clamped to 1–64 blocks and results to 1–100.
- `GET /v1/blocks` — inspect the block at the active player's feet; optional `x`, `y`, and `z` inspect a loaded block within 32 blocks.
- `GET /v1/players` — list all online players with UUID, health, food, experience, game mode, dimension, and position. Returns block/state/fluid IDs, light, solidity, block-entity flag, and destroy speed.
- `POST /v1/actions` — validated game action; requires JSON and bearer token.

All routes except health require the locally generated token in `config/aiworlddirector.token`. The bridge applies a 120-request-per-minute process-wide limit and rejects oversized or malformed JSON requests. The local bridge is for development only; it is not the hosted MCP relay.

## Action envelope

```json
{
  "action_id": "client-generated-unique-id",
  "session_id": "session-id-from-world-status",
  "type": "spawn_entity",
  "payload": {
    "entity": "minecraft:zombie",
    "count": 2,
    "radius": 8
  }
}
```

The `session_id` is recommended and, when supplied, must match the currently active world session. This prevents stale actions from a previous world session being applied to a newly opened world.

The same `action_id` must always be reused with the exact same request body. Reusing an ID with a different payload returns `409 action_id_conflict`. Successful results are cached in memory (maximum 256 entries) for the active session. This is not durable or cross-restart idempotency.

## Current local action types

- `spawn_entity` — allowlisted vanilla hostile and passive entities (including zombie, skeleton, creeper, spider, enderman, cow, sheep, pig, chicken, villager, wolf, cat, and iron golem); count 1–5, radius 2–16; world-border check.
- `give_item` — registered item ID and quantity 1–64; checks inventory capacity first.
- `set_time` — day, noon, sunset, night, or midnight.
- `set_weather` — clear, rain, or thunder; duration 20–24,000 ticks.
- `heal_player` — restore 1–20 health points.
- `feed_player` — restore 1–20 food points.
- `teleport_player` — move the active or named player to a safe, loaded, same-dimension location within 128 blocks; requires solid ground, no fluid, no collision, and world-border validation.
- `set_gamemode` — set the active or named player to survival, adventure, creative, or spectator.

Player-specific actions accept an optional `payload.player` field containing the exact online player name or UUID. If omitted, the first online player is targeted.

The mod schedules world mutations and world/player snapshots on the Minecraft server thread. Action results distinguish success from validation, session, timeout, and server-readiness errors.

## HTTP behavior

- `400`: malformed JSON or invalid action.
- `401`: missing or invalid bearer token.
- `405`: known endpoint with unsupported method; includes `Allow`.
- `409`: action ID reused with a different payload.
- `413`: request body exceeds 16 KiB.
- `415`: action request is not `application/json`.
- `429`: local request limit exceeded.
- `503`: server or player not ready.
- `504`: action execution timed out.
- `400`: invalid or unsafe block/teleport coordinates.

Responses use `Cache-Control: no-store`, security headers, and a per-request `X-Request-Id`.

## Future relay transport

The mod should initiate an outbound persistent TLS connection to the relay. WebSocket is the initial candidate. The relay binds each authenticated mod installation to an owner and active world session. No inbound router port-forwarding is required.

## Disconnect behavior

If the mod loses its relay connection, it continues as normal Minecraft. Pending actions expire and are not replayed after reconnect unless the user explicitly requests a fresh action. The MCP server reports the world as disconnected.
