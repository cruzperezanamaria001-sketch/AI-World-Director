# AI World Director — Custom Remote MCP Server

This is a custom remote MCP server scaffold, not a local-only MCP process.

## Connection model

- ChatGPT will connect to a stable HTTPS MCP URL, for example `https://<your-domain>/mcp`.
- The intended MCP endpoint uses MCP Streamable HTTP transport.
- ChatGPT authenticates with OAuth 2.1 Authorization Code + PKCE.
- The Forge mod will make an outbound authenticated TLS connection to the relay service.
- The relay routes authorized tool requests between the MCP server and the correct active Minecraft world.

The player's PC does not need a public inbound port or router port-forwarding. A managed tunnel can be used temporarily during development; production should use a stable domain and controlled relay.

## Current implementation status

The Node/TypeScript service currently provides `/health` (process health) and `/ready` (HTTP 503 until dependencies are configured), and deliberately returns HTTP 503 from `/mcp`. Do not connect a public client or describe this scaffold as a functioning MCP server until OAuth discovery/token validation, the MCP transport, and the relay are implemented and tested.

## Planned tools

Read:
- get_world_status
- get_player_status
- get_recent_events
- get_event_history
- get_nearby_entities
- inspect_block
- list_online_players

Actions:
- spawn_entity
- give_item
- set_time
- set_weather
- heal_player
- feed_player
- teleport_player
- set_gamemode
- create_event
- execute_director_action

## Security

OAuth credentials for ChatGPT and device credentials for the Forge mod are separate. Use short-lived tokens, scopes, per-installation revocation, session binding, rate limits, validation, and action audit logs. Never commit secrets, OAuth keys, or device tokens.

See [architecture](../docs/ARCHITECTURE.md) and [remote protocol](../docs/PROTOCOL.md).
