# Architecture

## Product shape

AI World Director is a remote custom MCP server connected to a Forge mod running in the player's Minecraft instance. ChatGPT will connect to the hosted MCP server through a stable HTTPS URL and authenticate with OAuth 2.1.

The Forge mod must not expose an unauthenticated or publicly reachable game-control HTTP endpoint.

## Components

### 1. Minecraft Forge mod

Runs inside the integrated or dedicated Minecraft server.

Responsibilities:
- Observe server-side player and world state.
- Track recent gameplay events through Forge events and controlled tick sampling.
- Expose player vitals, experience, armor, inventory, offhand, game mode, dimension, position, online-player roster, nearby entities, block inspection, world time, weather, difficulty, spawn point, and world-border information.
- Maintain an outbound authenticated connection to the relay service (planned).
- Receive validated director actions from the relay and schedule mutations on the Minecraft server thread.
- Return authoritative action results and maintain a bounded event history.

The current local prototype exposes a loopback-only HTTP bridge for development, including safe teleport and game-mode changes that can target a player by exact online name or UUID. It has request validation, local rate limiting, per-session IDs, bounded action-result caching, and eight bounded actions. It is not yet a production relay client.

### 2. Hosted MCP server

A separately deployed custom MCP server with a stable HTTPS URL, for example `https://<your-domain>/mcp`.

Responsibilities:
- Implement MCP tools for ChatGPT.
- Authenticate the ChatGPT connection using OAuth 2.1 Authorization Code with PKCE.
- Validate access tokens, scopes, audience, expiry, and issuer.
- Expose only the intended game-control tools.
- Route authorized tool requests to the correct active Minecraft session through the relay.
- Enforce per-session authorization, rate limits, action limits, and audit logging.

The current Node/TypeScript service is a scaffold. Its `/mcp` route intentionally returns HTTP 503 until OAuth, MCP Streamable HTTP transport, and relay routing are implemented.

### 3. Secure relay / tunnel

The mod should establish an outbound TLS connection (WebSocket or equivalent persistent channel) to a relay endpoint hosted alongside the MCP service. The relay maps an authenticated MCP user/session to the correct active Minecraft instance.

This provides the public server URL ChatGPT needs without exposing the player's local game server. A managed tunnel may be used during development, but production should use a stable HTTPS domain and a controlled relay service.

### 4. Mixed director loop

- Periodic snapshots allow the director to notice gradual changes.
- Important gameplay events are sent through the relay and made available to the active MCP session.
- Cooldowns and event coalescing avoid flooding the conversation with duplicate updates.
- ChatGPT chooses whether to act, and which action to take.
- The mod never independently chooses a punishment or reward.
- The MCP server does not claim to run ChatGPT decisions in the background; decisions occur when the active ChatGPT session invokes tools or processes delivered context.

## Current local bridge contract

- Binds to `127.0.0.1:38765` only.
- Reads a locally generated bearer token from the Minecraft config directory.
- Enforces a request-size limit, JSON content-type checks, malformed-body rejection, and a process-wide request-rate limit.
- Uses per-world-session IDs; action requests may include the ID to reject stale commands.
- Caches up to 256 successful action results and rejects action-ID reuse with a different request body.
- Executes player/world snapshots and game mutations on the Minecraft server thread.
- Exposes bounded event history, online-player roster, nearby-entity snapshots, block inspection, and structured status responses.
- Shuts down its HTTP executor when the Minecraft server stops.

## OAuth and identity

- Use OAuth 2.1 Authorization Code flow with PKCE for the MCP endpoint.
- Use short-lived access tokens and refresh-token rotation where supported.
- Validate issuer, audience, signature, expiry, scopes, and redirect URI.
- Keep OAuth client secrets, signing keys, and relay credentials in deployment secrets, never in Git.
- Use separate identities/credentials for ChatGPT-to-MCP OAuth and mod-to-relay device authentication.
- Provide revocation and session disconnect controls.

## Security and reliability

- Publicly expose only the HTTPS MCP/OAuth and relay endpoints.
- The Minecraft mod makes outbound TLS connections; do not ask users to open inbound router ports.
- Authenticate each mod instance separately and allow users to revoke it.
- Validate entity IDs, item IDs, counts, duration, coordinates, and payload size.
- Use configurable limits for spawns and item quantities.
- Require explicit opt-in for destructive or irreversible actions.
- Never edit player NBT or world files directly.
- Run all game mutations on the logical server thread.
- Local action IDs are deduplicated in memory only. The hosted relay must add durable, session-scoped idempotency before production.
- Write an append-only action audit log.
- Expire queued actions when the session disconnects.
- If the relay or internet disconnects, Minecraft continues normally and no stale actions execute.

## Development note

The initial localhost HTTP bridge is temporary. It must be replaced by the outbound authenticated relay client before the project is considered ready for ChatGPT's remote MCP connection.
