package com.aiworlddirector.bridge;

import com.aiworlddirector.AIWorldDirector;
import com.aiworlddirector.events.WorldEventLog;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.phys.AABB;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.registries.ForgeRegistries;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

public final class BridgeServer {
    private static final Gson GSON = new Gson();
    private static final int PORT = 38765;
    private static final int MAX_REQUEST_BYTES = 16_384;
    private static final int MAX_CACHED_ACTIONS = 256;
    private static final long RATE_WINDOW_MILLIS = 60_000L;
    private static final int MAX_REQUESTS_PER_WINDOW = 120;

    private static volatile HttpServer httpServer;
    private static volatile ExecutorService httpExecutor;
    private static volatile MinecraftServer minecraftServer;
    private static volatile String token;
    private static volatile String sessionId;
    private static final Map<String, JsonObject> ACTION_RESULTS = new LinkedHashMap<>();
    private static final Map<String, String> ACTION_FINGERPRINTS = new LinkedHashMap<>();
    private static final Map<String, CompletableFuture<JsonObject>> ACTION_IN_FLIGHT = new LinkedHashMap<>();
    private static final AtomicLong RATE_WINDOW_START = new AtomicLong(System.currentTimeMillis());
    private static final AtomicInteger RATE_REQUESTS = new AtomicInteger();

    private BridgeServer() {}

    public static synchronized void start(MinecraftServer server) {
        if (httpServer != null) return;
        minecraftServer = server;
        sessionId = UUID.randomUUID().toString();
        ACTION_RESULTS.clear();
        ACTION_FINGERPRINTS.clear();
        ACTION_IN_FLIGHT.clear();
        WorldEventLog.reset();
        RATE_WINDOW_START.set(System.currentTimeMillis());
        RATE_REQUESTS.set(0);
        try {
            token = loadOrCreateToken();
            HttpServer instance = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            instance.createContext("/", BridgeServer::handle);
            ExecutorService executor = Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "AIWorldDirector-HTTP");
                thread.setDaemon(true);
                return thread;
            });
            instance.setExecutor(executor);
            instance.start();
            httpExecutor = executor;
            httpServer = instance;
            AIWorldDirector.LOGGER.info("AI World Director bridge listening on 127.0.0.1:{}", PORT);
            AIWorldDirector.LOGGER.info("Bridge token saved in config/aiworlddirector.token (keep it private).");
            WorldEventLog.add("bridge_started", "Local AI bridge started; session " + sessionId);
        } catch (Exception exception) {
            minecraftServer = null;
            sessionId = null;
            AIWorldDirector.LOGGER.error("Could not start the local AI bridge", exception);
        }
    }

    public static synchronized void stop() {
        HttpServer current = httpServer;
        ExecutorService executor = httpExecutor;
        httpServer = null;
        httpExecutor = null;
        minecraftServer = null;
        sessionId = null;
        token = null;
        synchronized (ACTION_RESULTS) {
            for (CompletableFuture<JsonObject> pending : ACTION_IN_FLIGHT.values()) {
                pending.complete(error("server_stopping"));
            }
            ACTION_IN_FLIGHT.clear();
            ACTION_RESULTS.clear();
            ACTION_FINGERPRINTS.clear();
        }
        if (current != null) current.stop(1);
        if (executor != null) executor.shutdownNow();
    }

    private static String loadOrCreateToken() throws IOException {
        Path path = FMLPaths.CONFIGDIR.get().resolve("aiworlddirector.token");
        if (Files.exists(path)) {
            String existing = Files.readString(path, StandardCharsets.UTF_8).trim();
            if (existing.isEmpty()) {
                throw new IOException("Bridge token file is empty; remove config/aiworlddirector.token to generate a new token.");
            }
            restrictTokenFilePermissions(path);
            return existing;
        }
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Files.createDirectories(path.getParent());
        Files.writeString(path, generated, StandardCharsets.UTF_8);
        restrictTokenFilePermissions(path);
        return generated;
    }

    private static void restrictTokenFilePermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            ));
        } catch (UnsupportedOperationException ignored) {
            // Windows filesystems do not expose POSIX permissions.
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try {
            exchange.getResponseHeaders().set("X-Request-Id", UUID.randomUUID().toString());
            if (!allowRequest()) {
                respond(exchange, 429, error("rate_limited"));
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("GET".equals(method) && "/health".equals(path)) {
                JsonObject health = ok("ready");
                health.addProperty("service", "ai-world-director-local-bridge");
                health.addProperty("protocol_version", "1");
                health.addProperty("session_id", sessionId == null ? "" : sessionId);
                health.addProperty("server_started", minecraftServer != null);
                respond(exchange, minecraftServer == null ? 503 : 200, health);
                return;
            }

            if (!authorized(exchange)) {
                respond(exchange, 401, error("unauthorized"));
                return;
            }

            if ("/v1/player".equals(path) || "/v1/world".equals(path) || "/v1/events".equals(path)
                    || "/v1/entities".equals(path) || "/v1/blocks".equals(path) || "/v1/players".equals(path) || "/v1/actions".equals(path)) {
                boolean allowedMethod = ("/v1/actions".equals(path) && "POST".equals(method))
                        || (!"/v1/actions".equals(path) && "GET".equals(method));
                if (!allowedMethod) {
                    exchange.getResponseHeaders().set("Allow", "/v1/actions".equals(path) ? "POST" : "GET");
                    respond(exchange, 405, error("method_not_allowed"));
                    return;
                }
            }

            if ("GET".equals(method) && "/v1/player".equals(path)) {
                JsonObject result = playerStatus();
                respond(exchange, result.get("ok").getAsBoolean() ? 200 : 503, result);
            } else if ("GET".equals(method) && "/v1/world".equals(path)) {
                JsonObject result = worldStatus();
                respond(exchange, result.get("ok").getAsBoolean() ? 200 : 503, result);
            } else if ("GET".equals(method) && "/v1/events".equals(path)) {
                respond(exchange, 200, eventsStatus(parseEventLimit(exchange)));
            } else if ("GET".equals(method) && "/v1/entities".equals(path)) {
                JsonObject result = entitiesStatus(exchange);
                respond(exchange, result.get("ok").getAsBoolean() ? 200 : 503, result);
            } else if ("GET".equals(method) && "/v1/blocks".equals(path)) {
                JsonObject result = blockStatus(exchange);
                respond(exchange, result.get("ok").getAsBoolean() ? 200 : 400, result);
            } else if ("GET".equals(method) && "/v1/players".equals(path)) {
                JsonObject result = playersStatus();
                respond(exchange, result.get("ok").getAsBoolean() ? 200 : 503, result);
            } else if ("POST".equals(method) && "/v1/actions".equals(path)) {
                String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                    respond(exchange, 415, error("content_type_must_be_json"));
                    return;
                }
                String length = exchange.getRequestHeaders().getFirst("Content-Length");
                if (length != null) {
                    try {
                        if (Long.parseLong(length) > MAX_REQUEST_BYTES) {
                            respond(exchange, 413, error("request_too_large"));
                            return;
                        }
                    } catch (NumberFormatException ignored) {
                        respond(exchange, 400, error("invalid_content_length"));
                        return;
                    }
                }
                byte[] requestBytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
                if (requestBytes.length == 0) {
                    respond(exchange, 400, error("empty_request_body"));
                    return;
                }
                if (requestBytes.length > MAX_REQUEST_BYTES) {
                    respond(exchange, 413, error("request_too_large"));
                    return;
                }
                JsonObject request;
                try {
                    var parsed = JsonParser.parseString(new String(requestBytes, StandardCharsets.UTF_8));
                    if (!parsed.isJsonObject()) {
                        respond(exchange, 400, error("request_must_be_json_object"));
                        return;
                    }
                    request = parsed.getAsJsonObject();
                } catch (RuntimeException parseError) {
                    respond(exchange, 400, error("invalid_json"));
                    return;
                }
                JsonObject result = executeAction(request);
                int status = result.get("ok").getAsBoolean() ? 200 : actionErrorStatus(result);
                respond(exchange, status, result);
            } else {
                respond(exchange, 404, error("not_found"));
            }
        } catch (Exception exception) {
            AIWorldDirector.LOGGER.warn("Bridge request failed: {}", exception.toString());
            if (exchange.getResponseCode() == -1) {
                respond(exchange, 500, error("internal_error"));
            }
        } finally {
            exchange.close();
        }
    }

    private static boolean allowRequest() {
        long now = System.currentTimeMillis();
        long start = RATE_WINDOW_START.get();
        if (now - start >= RATE_WINDOW_MILLIS && RATE_WINDOW_START.compareAndSet(start, now)) {
            RATE_REQUESTS.set(0);
        }
        return RATE_REQUESTS.incrementAndGet() <= MAX_REQUESTS_PER_WINDOW;
    }

    private static int parseEventLimit(HttpExchange exchange) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return 50;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && "limit".equals(parts[0])) {
                try {
                    return Math.max(1, Math.min(200, Integer.parseInt(parts[1])));
                } catch (NumberFormatException ignored) {
                    return 50;
                }
            }
        }
        return 50;
    }

    private static int actionErrorStatus(JsonObject result) {
        String error = result.has("error") ? result.get("error").getAsString() : "";
        if ("action_id_conflict".equals(error)) return 409;
        if ("action_timeout".equals(error)) return 504;
        if ("server_not_ready".equals(error) || "no_player_online".equals(error)) return 503;
        return 400;
    }

    private static boolean authorized(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        String currentToken = token;
        if (header == null || currentToken == null || currentToken.isEmpty()) return false;
        byte[] supplied = header.getBytes(StandardCharsets.UTF_8);
        byte[] expected = ("Bearer " + currentToken).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(supplied, expected);
    }

    private static JsonObject playerStatus() {
        MinecraftServer server = minecraftServer;
        if (server == null) return error("server_not_ready");
        return onServerThread(server, () -> {
            ServerPlayer player = firstPlayer(server);
            if (player == null) return error("no_player_online");
            JsonObject result = ok("player_status");
            result.addProperty("session_id", sessionId);
            result.addProperty("name", player.getGameProfile().getName());
            result.addProperty("health", player.getHealth());
            result.addProperty("max_health", player.getMaxHealth());
            result.addProperty("food", player.getFoodData().getFoodLevel());
            result.addProperty("saturation", player.getFoodData().getSaturationLevel());
            result.addProperty("experience_level", player.experienceLevel);
            result.addProperty("experience_progress", player.experienceProgress);
            result.addProperty("armor", player.getArmorValue());
            result.addProperty("on_ground", player.onGround());
            result.addProperty("x", player.getX());
            result.addProperty("y", player.getY());
            result.addProperty("z", player.getZ());
            result.addProperty("dimension", player.level().dimension().location().toString());
            result.addProperty("game_mode", player.gameMode.getGameModeForPlayer().getName());
            JsonArray inventory = new JsonArray();
            for (ItemStack stack : player.getInventory().items) {
                if (!stack.isEmpty()) {
                    JsonObject item = new JsonObject();
                    ResourceLocation itemKey = ForgeRegistries.ITEMS.getKey(stack.getItem());
                    item.addProperty("id", itemKey == null ? "unknown" : itemKey.toString());
                    item.addProperty("count", stack.getCount());
                    inventory.add(item);
                }
            }
            result.add("inventory", inventory);
            ItemStack offhand = player.getOffhandItem();
            if (!offhand.isEmpty()) {
                JsonObject held = new JsonObject();
                ResourceLocation key = ForgeRegistries.ITEMS.getKey(offhand.getItem());
                held.addProperty("id", key == null ? "unknown" : key.toString());
                held.addProperty("count", offhand.getCount());
                result.add("offhand", held);
            }
            return result;
        });
    }

    private static JsonObject worldStatus() {
        MinecraftServer server = minecraftServer;
        if (server == null) return error("server_not_ready");
        return onServerThread(server, () -> {
            ServerLevel level = server.overworld();
            JsonObject result = ok("world_status");
            result.addProperty("session_id", sessionId);
            result.addProperty("day_time", level.getDayTime());
            result.addProperty("game_time", level.getGameTime());
            result.addProperty("day", Math.floorDiv(level.getDayTime(), 24000L));
            result.addProperty("raining", level.isRaining());
            result.addProperty("thundering", level.isThundering());
            result.addProperty("online_players", server.getPlayerList().getPlayers().size());
            result.addProperty("dimension", level.dimension().location().toString());
            result.addProperty("difficulty", level.getDifficulty().getKey());
            result.addProperty("spawn_x", level.getSharedSpawnPos().getX());
            result.addProperty("spawn_y", level.getSharedSpawnPos().getY());
            result.addProperty("spawn_z", level.getSharedSpawnPos().getZ());
            result.addProperty("world_border_size", level.getWorldBorder().getSize());
            return result;
        });
    }

    private static JsonObject onServerThread(MinecraftServer server, Supplier<JsonObject> supplier) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        server.execute(() -> {
            try {
                future.complete(supplier.get());
            } catch (Exception exception) {
                future.complete(error("snapshot_failed"));
            }
        });
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception exception) {
            return error("snapshot_timeout");
        }
    }

    private static JsonObject eventsStatus(int limit) {
        JsonObject result = ok("recent_events");
        result.addProperty("session_id", sessionId);
        JsonArray array = new JsonArray();
        WorldEventLog.recent(limit).forEach(array::add);
        result.add("events", array);
        return result;
    }


    private static String queryParameter(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && key.equals(parts[0])) return parts[1];
        }
        return null;
    }

    private static int queryInt(HttpExchange exchange, String key, int fallback, int min, int max) {
        String value = queryParameter(exchange, key);
        if (value == null) return fallback;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(value)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static JsonObject entitiesStatus(HttpExchange exchange) {
        MinecraftServer server = minecraftServer;
        if (server == null) return error("server_not_ready");
        int radius = queryInt(exchange, "radius", 24, 1, 64);
        int limit = queryInt(exchange, "limit", 50, 1, 100);
        return onServerThread(server, () -> {
            ServerPlayer player = firstPlayer(server);
            if (player == null) return error("no_player_online");
            ServerLevel level = (ServerLevel) player.level();
            AABB area = player.getBoundingBox().inflate(radius);
            JsonArray entities = new JsonArray();
            List<Entity> nearby = new ArrayList<>(level.getEntities(player, area, Entity::isAlive));
            nearby.sort(java.util.Comparator.comparingDouble(player::distanceTo));
            int count = 0;
            for (Entity entity : nearby) {
                if (count++ >= limit) break;
                JsonObject entry = new JsonObject();
                ResourceLocation type = ForgeRegistries.ENTITY_TYPES.getKey(entity.getType());
                entry.addProperty("uuid", entity.getUUID().toString());
                entry.addProperty("type", type == null ? "unknown" : type.toString());
                entry.addProperty("name", entity.getName().getString());
                entry.addProperty("x", entity.getX());
                entry.addProperty("y", entity.getY());
                entry.addProperty("z", entity.getZ());
                entry.addProperty("distance", Math.round(entity.distanceTo(player) * 100.0) / 100.0);
                entry.addProperty("alive", entity.isAlive());
                if (entity instanceof LivingEntity living) {
                    entry.addProperty("health", living.getHealth());
                    entry.addProperty("max_health", living.getMaxHealth());
                    if (entity instanceof AgeableMob ageable) entry.addProperty("is_baby", ageable.isBaby());
                }
                entities.add(entry);
            }
            JsonObject result = ok("nearby_entities");
            result.addProperty("session_id", sessionId);
            result.addProperty("dimension", player.level().dimension().location().toString());
            result.addProperty("radius", radius);
            result.addProperty("returned", entities.size());
            result.add("entities", entities);
            return result;
        });
    }

    private static JsonObject blockStatus(HttpExchange exchange) {
        MinecraftServer server = minecraftServer;
        if (server == null) return error("server_not_ready");
        String rawX = queryParameter(exchange, "x");
        String rawY = queryParameter(exchange, "y");
        String rawZ = queryParameter(exchange, "z");
        boolean hasAnyCoordinate = rawX != null || rawY != null || rawZ != null;
        if (hasAnyCoordinate && (rawX == null || rawY == null || rawZ == null)) {
            return error("coordinates_must_include_x_y_z");
        }
        return onServerThread(server, () -> {
            ServerPlayer player = firstPlayer(server);
            if (player == null) return error("no_player_online");
            BlockPos pos = player.blockPosition();
            if (hasAnyCoordinate) {
                try {
                    pos = new BlockPos(Integer.parseInt(rawX), Integer.parseInt(rawY), Integer.parseInt(rawZ));
                } catch (NumberFormatException invalid) {
                    return error("invalid_block_coordinates");
                }
                if (pos.distSqr(player.blockPosition()) > 32L * 32L) {
                    return error("block_query_too_far");
                }
            }
            ServerLevel level = (ServerLevel) player.level();
            if (!level.isInWorldBounds(pos)) return error("block_out_of_world_bounds");
            if (!level.hasChunkAt(pos)) return error("block_chunk_not_loaded");
            BlockState state = level.getBlockState(pos);
            ResourceLocation blockId = ForgeRegistries.BLOCKS.getKey(state.getBlock());
            ResourceLocation fluidId = ForgeRegistries.FLUIDS.getKey(state.getFluidState().getType());
            JsonObject result = ok("block_status");
            result.addProperty("session_id", sessionId);
            result.addProperty("dimension", level.dimension().location().toString());
            result.addProperty("x", pos.getX());
            result.addProperty("y", pos.getY());
            result.addProperty("z", pos.getZ());
            result.addProperty("block", blockId == null ? "unknown" : blockId.toString());
            result.addProperty("state", state.toString());
            result.addProperty("fluid", fluidId == null ? "unknown" : fluidId.toString());
            result.addProperty("is_air", state.isAir());
            result.addProperty("solid", state.isSolid());
            result.addProperty("has_block_entity", state.hasBlockEntity());
            result.addProperty("block_light", level.getBrightness(LightLayer.BLOCK, pos));
            result.addProperty("sky_light", level.getBrightness(LightLayer.SKY, pos));
            result.addProperty("destroy_speed", state.getDestroySpeed(level, pos));
            return result;
        });
    }


    private static JsonObject playersStatus() {
        MinecraftServer server = minecraftServer;
        if (server == null) return error("server_not_ready");
        return onServerThread(server, () -> {
            JsonArray players = new JsonArray();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                JsonObject entry = new JsonObject();
                entry.addProperty("uuid", player.getUUID().toString());
                entry.addProperty("name", player.getGameProfile().getName());
                entry.addProperty("health", player.getHealth());
                entry.addProperty("food", player.getFoodData().getFoodLevel());
                entry.addProperty("experience_level", player.experienceLevel);
                entry.addProperty("game_mode", player.gameMode.getGameModeForPlayer().getName());
                entry.addProperty("dimension", player.level().dimension().location().toString());
                entry.addProperty("x", player.getX());
                entry.addProperty("y", player.getY());
                entry.addProperty("z", player.getZ());
                players.add(entry);
            }
            JsonObject result = ok("online_players");
            result.addProperty("session_id", sessionId);
            result.addProperty("count", players.size());
            result.add("players", players);
            return result;
        });
    }

    private static ServerPlayer targetPlayer(MinecraftServer server, JsonObject payload) {
        if (!payload.has("player")) return firstPlayer(server);
        if (!payload.get("player").isJsonPrimitive()
                || !payload.get("player").getAsJsonPrimitive().isString()) return null;
        String target = payload.get("player").getAsString();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.getGameProfile().getName().equalsIgnoreCase(target)
                    || player.getUUID().toString().equalsIgnoreCase(target)) return player;
        }
        return null;
    }

    private static JsonObject executeAction(JsonObject request) throws Exception {
        String actionId = stringValue(request, "action_id", "");
        if (actionId.isBlank() || actionId.length() > 128 || !actionId.matches("[A-Za-z0-9._:-]+")) {
            return error("invalid_action_id");
        }
        String requestedSession = stringValue(request, "session_id", "");
        if (!requestedSession.isBlank() && !requestedSession.equals(sessionId)) {
            return error("stale_session");
        }
        String fingerprint = fingerprint(request);
        CompletableFuture<JsonObject> pending;
        boolean owner = false;
        synchronized (ACTION_RESULTS) {
            JsonObject cached = ACTION_RESULTS.get(actionId);
            if (cached != null) {
                if (!fingerprint.equals(ACTION_FINGERPRINTS.get(actionId))) return error("action_id_conflict");
                return cached.deepCopy();
            }
            String knownFingerprint = ACTION_FINGERPRINTS.get(actionId);
            if (knownFingerprint != null && !fingerprint.equals(knownFingerprint)) {
                return error("action_id_conflict");
            }
            pending = ACTION_IN_FLIGHT.get(actionId);
            if (pending == null) {
                pending = new CompletableFuture<>();
                ACTION_IN_FLIGHT.put(actionId, pending);
                ACTION_FINGERPRINTS.put(actionId, fingerprint);
                owner = true;
            }
        }

        if (owner) {
            CompletableFuture<JsonObject> execution;
            try {
                execution = executeActionOnce(request);
            } catch (RuntimeException rejected) {
                execution = CompletableFuture.completedFuture(error("server_not_ready"));
            }
            CompletableFuture<JsonObject> sharedResult = pending;
            execution.whenComplete((result, failure) -> {
                JsonObject resolved = failure == null && result != null ? result : error("action_failed");
                synchronized (ACTION_RESULTS) {
                    if (ACTION_IN_FLIGHT.get(actionId) == sharedResult) {
                        ACTION_IN_FLIGHT.remove(actionId);
                        if (resolved.has("ok") && resolved.get("ok").getAsBoolean()) {
                            ACTION_RESULTS.put(actionId, resolved.deepCopy());
                            while (ACTION_RESULTS.size() > MAX_CACHED_ACTIONS) {
                                String oldest = ACTION_RESULTS.keySet().iterator().next();
                                ACTION_RESULTS.remove(oldest);
                                ACTION_FINGERPRINTS.remove(oldest);
                            }
                        } else {
                            ACTION_FINGERPRINTS.remove(actionId);
                        }
                    }
                }
                sharedResult.complete(resolved);
            });
        }

        try {
            return pending.get(8, TimeUnit.SECONDS).deepCopy();
        } catch (java.util.concurrent.TimeoutException timeout) {
            // Keep the in-flight entry: a retry with this action_id joins the same
            // execution instead of scheduling a duplicate mutation.
            return error("action_timeout");
        } catch (Exception exception) {
            return error("action_failed");
        }
    }

    private static String fingerprint(JsonObject request) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(request.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static CompletableFuture<JsonObject> executeActionOnce(JsonObject request) {
        MinecraftServer server = minecraftServer;
        if (server == null) return CompletableFuture.completedFuture(error("server_not_ready"));
        if (!request.has("type") || !request.get("type").isJsonPrimitive()
                || !request.get("type").getAsJsonPrimitive().isString()) {
            return CompletableFuture.completedFuture(error("missing_action_type"));
        }
        String type = request.get("type").getAsString();
        if (request.has("payload") && !request.get("payload").isJsonObject()) {
            return CompletableFuture.completedFuture(error("payload_must_be_object"));
        }
        JsonObject payload = request.has("payload") ? request.getAsJsonObject("payload") : new JsonObject();

        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        server.execute(() -> {
            try {
                ServerPlayer player = targetPlayer(server, payload);
                boolean targetSpecified = payload.has("player");
                String playerError = targetSpecified ? "target_player_not_found" : "no_player_online";
                JsonObject result = switch (type) {
                    case "set_time" -> setTime(server, payload);
                    case "set_weather" -> setWeather(server, payload);
                    case "spawn_entity" -> player == null ? error(playerError) : spawnEntities(player, payload);
                    case "give_item" -> player == null ? error(playerError) : giveItem(player, payload);
                    case "heal_player" -> player == null ? error(playerError) : healPlayer(player, payload);
                    case "feed_player" -> player == null ? error(playerError) : feedPlayer(player, payload);
                    case "teleport_player" -> player == null ? error(playerError) : teleportPlayer(player, payload);
                    case "set_gamemode" -> player == null ? error(playerError) : setGameMode(player, payload);
                    default -> error("unsupported_action");
                };
                future.complete(result);
            } catch (Exception exception) {
                AIWorldDirector.LOGGER.warn("Director action failed: {}", exception.toString());
                future.complete(error("action_failed"));
            }
        });
        return future;
    }

    private static JsonObject spawnEntities(ServerPlayer player, JsonObject payload) {
        String id = stringValue(payload, "entity", "minecraft:zombie");
        if (!List.of("minecraft:zombie", "minecraft:skeleton", "minecraft:creeper",
                "minecraft:spider", "minecraft:enderman", "minecraft:witch", "minecraft:slime",
                "minecraft:cow", "minecraft:sheep", "minecraft:pig", "minecraft:chicken",
                "minecraft:villager", "minecraft:wolf", "minecraft:cat", "minecraft:iron_golem").contains(id)) {
            return error("entity_not_allowed");
        }
        int count = intValue(payload, "count", 1);
        int radius = intValue(payload, "radius", 5);
        if (count < 1 || count > 5 || radius < 2 || radius > 16) return error("invalid_spawn_limits");
        ResourceLocation key = ResourceLocation.tryParse(id);
        EntityType<?> entityType = key == null ? null : ForgeRegistries.ENTITY_TYPES.getValue(key);
        if (entityType == null) return error("unknown_entity");
        ServerLevel level = player.serverLevel();
        int spawned = 0;
        for (int i = 0; i < count; i++) {
            double angle = (Math.PI * 2.0 * i) / count;
            double x = player.getX() + Math.cos(angle) * radius;
            double z = player.getZ() + Math.sin(angle) * radius;
            BlockPos pos = BlockPos.containing(x, player.getY(), z);
            Entity entity = entityType.create(level);
            if (entity != null) {
                entity.moveTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
                        level.random.nextFloat() * 360.0F, 0.0F);
                if (level.getWorldBorder().isWithinBounds(pos)
                        && level.noCollision(entity) && level.addFreshEntity(entity)) spawned++;
            }
        }
        WorldEventLog.add("director_action", "Spawned " + spawned + " " + id);
        JsonObject result = ok("spawn_entity");
        result.addProperty("requested", count);
        result.addProperty("spawned", spawned);
        result.addProperty("entity", id);
        if (spawned < count) result.addProperty("warning", "some_entities_could_not_spawn");
        return result;
    }

    private static JsonObject giveItem(ServerPlayer player, JsonObject payload) {
        String id = stringValue(payload, "item", "minecraft:diamond");
        int count = intValue(payload, "count", 1);
        if (count < 1 || count > 64) return error("invalid_item_count");
        ResourceLocation key = ResourceLocation.tryParse(id);
        Item item = key == null ? null : ForgeRegistries.ITEMS.getValue(key);
        if (item == null || item == net.minecraft.world.item.Items.AIR) return error("unknown_item");
        int capacity = 0;
        ItemStack comparison = new ItemStack(item);
        for (ItemStack slot : player.getInventory().items) {
            if (slot.isEmpty()) {
                capacity += item.getMaxStackSize();
            } else if (ItemStack.isSameItemSameTags(slot, comparison)) {
                capacity += Math.max(0, slot.getMaxStackSize() - slot.getCount());
            }
            if (capacity >= count) break;
        }
        if (capacity < count) return error("inventory_full");

        ItemStack reward = new ItemStack(item, count);
        if (!player.getInventory().add(reward) || !reward.isEmpty()) {
            return error("inventory_insert_failed");
        }
        WorldEventLog.add("director_reward", "Gave " + count + " " + id);
        JsonObject result = ok("give_item");
        result.addProperty("item", id);
        result.addProperty("count", count);
        return result;
    }

    private static JsonObject healPlayer(ServerPlayer player, JsonObject payload) {
        int amount = intValue(payload, "amount", 4);
        if (amount < 1 || amount > 20) return error("invalid_heal_amount");
        float before = player.getHealth();
        player.heal(amount);
        float healed = player.getHealth() - before;
        WorldEventLog.add("director_action", "Restored " + healed + " health to " + player.getGameProfile().getName());
        JsonObject result = ok("heal_player");
        result.addProperty("requested", amount);
        result.addProperty("restored", healed);
        result.addProperty("health", player.getHealth());
        return result;
    }

    private static JsonObject feedPlayer(ServerPlayer player, JsonObject payload) {
        int amount = intValue(payload, "amount", 4);
        if (amount < 1 || amount > 20) return error("invalid_food_amount");
        int before = player.getFoodData().getFoodLevel();
        player.getFoodData().eat(amount, 0.5F);
        int restored = player.getFoodData().getFoodLevel() - before;
        WorldEventLog.add("director_action", "Restored " + restored + " food points to " + player.getGameProfile().getName());
        JsonObject result = ok("feed_player");
        result.addProperty("requested", amount);
        result.addProperty("restored", restored);
        result.addProperty("food", player.getFoodData().getFoodLevel());
        return result;
    }



    private static JsonObject setGameMode(ServerPlayer player, JsonObject payload) {
        String value = stringValue(payload, "value", "survival").toLowerCase(Locale.ROOT);
        GameType mode = switch (value) {
            case "survival" -> GameType.SURVIVAL;
            case "creative" -> GameType.CREATIVE;
            case "adventure" -> GameType.ADVENTURE;
            case "spectator" -> GameType.SPECTATOR;
            default -> null;
        };
        if (mode == null) return error("invalid_game_mode");
        player.setGameMode(mode);
        WorldEventLog.add("director_action", "Changed " + player.getGameProfile().getName()
                + " game mode to " + value);
        JsonObject result = ok("set_gamemode");
        result.addProperty("player", player.getGameProfile().getName());
        result.addProperty("game_mode", value);
        return result;
    }

    private static JsonObject teleportPlayer(ServerPlayer player, JsonObject payload) {
        double x = doubleValue(payload, "x", Double.NaN);
        double y = doubleValue(payload, "y", Double.NaN);
        double z = doubleValue(payload, "z", Double.NaN);
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return error("invalid_teleport_coordinates");
        }
        ServerLevel level = (ServerLevel) player.level();
        if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) {
            return error("teleport_y_out_of_bounds");
        }
        if (player.distanceToSqr(x, y, z) > 128.0 * 128.0) {
            return error("teleport_too_far");
        }
        BlockPos target = BlockPos.containing(x, y, z);
        if (!level.getWorldBorder().isWithinBounds(target)) return error("teleport_outside_world_border");
        if (!level.hasChunkAt(target) || !level.hasChunkAt(target.below())) return error("teleport_chunk_not_loaded");
        if (!level.getBlockState(target.below()).isSolid()
                || !level.getFluidState(target).isEmpty()) return error("teleport_destination_not_safe");
        double dx = x - player.getX();
        double dy = y - player.getY();
        double dz = z - player.getZ();
        if (!level.noCollision(player, player.getBoundingBox().move(dx, dy, dz))) {
            return error("teleport_destination_blocked");
        }
        player.teleportTo(x, y, z);
        WorldEventLog.add("director_action", "Teleported " + player.getGameProfile().getName()
                + " to " + target.getX() + ", " + target.getY() + ", " + target.getZ());
        JsonObject result = ok("teleport_player");
        result.addProperty("x", player.getX());
        result.addProperty("y", player.getY());
        result.addProperty("z", player.getZ());
        return result;
    }

    private static JsonObject setTime(MinecraftServer server, JsonObject payload) {
        String value = stringValue(payload, "value", "day").toLowerCase(Locale.ROOT);
        long time = switch (value) {
            case "day" -> 1000L;
            case "noon" -> 6000L;
            case "sunset" -> 12000L;
            case "night" -> 13000L;
            case "midnight" -> 18000L;
            default -> -1L;
        };
        if (time < 0) return error("invalid_time_value");
        ServerLevel level = server.overworld();
        long currentDayTime = level.getDayTime();
        long dayStart = Math.floorDiv(currentDayTime, 24000L) * 24000L;
        level.setDayTime(dayStart + time);
        WorldEventLog.add("director_action", "Changed time to " + value);
        return ok("set_time");
    }

    private static JsonObject setWeather(MinecraftServer server, JsonObject payload) {
        String value = stringValue(payload, "value", "clear").toLowerCase(Locale.ROOT);
        int duration = intValue(payload, "duration", 6000);
        if (duration < 20 || duration > 24000) return error("invalid_weather_duration");
        boolean rain = value.equals("rain") || value.equals("thunder");
        boolean thunder = value.equals("thunder");
        if (!value.equals("clear") && !rain && !thunder) return error("invalid_weather_value");
        server.overworld().setWeatherParameters(0, duration, rain, thunder);
        WorldEventLog.add("director_action", "Changed weather to " + value);
        return ok("set_weather");
    }

    private static ServerPlayer firstPlayer(MinecraftServer server) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        return players.isEmpty() ? null : players.get(0);
    }

    private static String stringValue(JsonObject object, String key, String fallback) {
        return object.has(key) && object.get(key).isJsonPrimitive()
                && object.get(key).getAsJsonPrimitive().isString()
                ? object.get(key).getAsString() : fallback;
    }

    private static int intValue(JsonObject object, String key, int fallback) {
        try {
            if (!object.has(key) || !object.get(key).isJsonPrimitive()
                    || !object.get(key).getAsJsonPrimitive().isNumber()) return fallback;
            return object.get(key).getAsInt();
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static double doubleValue(JsonObject object, String key, double fallback) {
        try {
            if (!object.has(key) || !object.get(key).isJsonPrimitive()
                    || !object.get(key).getAsJsonPrimitive().isNumber()) return fallback;
            return object.get(key).getAsDouble();
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static JsonObject ok(String message) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("message", message);
        return result;
    }

    private static JsonObject error(String message) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("error", message);
        return result;
    }

    private static void respond(HttpExchange exchange, int status, JsonObject body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Pragma", "no-cache");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
