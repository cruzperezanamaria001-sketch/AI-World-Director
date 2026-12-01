# Testing the local Minecraft bridge

This guide is for the Forge 1.20.1 development bridge. It listens only on `127.0.0.1:38765`; it is not the hosted MCP endpoint.

## Before testing

1. Start a world with AI World Director installed.
2. Open PowerShell in the Minecraft instance directory (the directory that contains `config`).
3. Load the local token:

```powershell
$Token = (Get-Content ".\config\aiworlddirector.token" -Raw).Trim()
$Headers = @{ Authorization = "Bearer $Token" }
$Base = "http://127.0.0.1:38765"
```

Keep the token private. Do not paste it into chat, commit it, or share screenshots that show it.

## Read-only checks

```powershell
Invoke-RestMethod "$Base/health"
Invoke-RestMethod "$Base/v1/player" -Headers $Headers
$World = Invoke-RestMethod "$Base/v1/world" -Headers $Headers
Invoke-RestMethod "$Base/v1/events?limit=25" -Headers $Headers
Invoke-RestMethod "$Base/v1/entities?radius=24&limit=50" -Headers $Headers
Invoke-RestMethod "$Base/v1/blocks" -Headers $Headers
Invoke-RestMethod "$Base/v1/players" -Headers $Headers
# Inspect a specific nearby block (within 32 blocks)
Invoke-RestMethod "$Base/v1/blocks?x=10&y=64&z=10" -Headers $Headers
```

Copy the `session_id` from the world response. Include it in action requests so commands from an older world cannot affect the current one.

## Send an action

```powershell
$Action = @{
  action_id = [guid]::NewGuid().ToString()
  session_id = $World.session_id
  type = "spawn_entity"
  payload = @{
    entity = "minecraft:zombie"
    count = 2
    radius = 6
  }
} | ConvertTo-Json -Depth 5

Invoke-RestMethod "$Base/v1/actions" -Method Post -Headers $Headers -ContentType "application/json" -Body $Action
```

## Other supported actions

Change `type` and `payload` as follows:

```json
{ "type": "give_item", "payload": { "item": "minecraft:golden_apple", "count": 1 } }
{ "type": "set_time", "payload": { "value": "night" } }
{ "type": "set_weather", "payload": { "value": "rain", "duration": 6000 } }
{ "type": "heal_player", "payload": { "amount": 6 } }
{ "type": "feed_player", "payload": { "amount": 6 } }
{ "type": "teleport_player", "payload": { "x": 120, "y": 65, "z": -40 } }
{ "type": "set_gamemode", "payload": { "value": "survival" } }
{ "type": "set_gamemode", "payload": { "player": "PlayerName", "value": "adventure" } }
```

Wrap each example in the same outer object with a fresh `action_id` and the current `session_id`.

## Expected protections

- Requests larger than 16 KiB are rejected.
- Action requests must use `application/json`.
- The bridge limits traffic to 120 requests per minute.
- Unknown methods and malformed JSON are rejected.
- Player-specific actions accept an optional `player` field with an online player's exact name or UUID.
- `set_gamemode` accepts only survival, adventure, creative, or spectator.
- `teleport_player` accepts only safe, loaded ground within 128 blocks; water, blocked destinations, unloaded chunks, and positions outside the world border are rejected.
- Nearby entity results are limited to 100 and radius is clamped to 1–64 blocks.
- Block inspection is limited to loaded positions within 32 blocks.
- Action IDs are idempotent while cached. Reusing an ID with a different body returns `409 action_id_conflict`.
- If an action takes longer than the HTTP wait window, retry the exact same body and action ID; the bridge joins the in-flight operation rather than scheduling a duplicate.
- The event history is capped at 200 entries and resets when a new world session starts.

If a request fails, check the Minecraft server log first. Never expose the token while asking for help.
