import express, { type NextFunction, type Request, type Response } from "express";
import { randomUUID } from "node:crypto";
import { config } from "./config.js";

const app = express();
app.disable("x-powered-by");

app.use((req: Request, res: Response, next: NextFunction) => {
  res.setHeader("X-Request-Id", randomUUID());
  res.setHeader("X-Content-Type-Options", "nosniff");
  res.setHeader("X-Frame-Options", "DENY");
  res.setHeader("Referrer-Policy", "no-referrer");
  res.setHeader("Cache-Control", "no-store");
  next();
});

app.use(express.json({ limit: "32kb", strict: true }));

app.get("/health", (_req, res) => {
  res.status(200).json({
    ok: true,
    service: "ai-world-director-mcp",
    status: "degraded",
    ready: false,
    mcp: "disabled",
    oauth: "not_configured",
    relay: "not_connected",
    uptime_seconds: Math.floor(process.uptime())
  });
});

app.get("/ready", (_req, res) => {
  res.status(503).json({
    ok: false,
    ready: false,
    reason: "mcp_oauth_and_relay_not_configured"
  });
});

// OAuth discovery and token validation must be implemented against the
// selected OAuth authorization server before exposing the MCP endpoint.
// Do not replace this with a static bearer token or accept unverified JWTs.
app.all("/mcp", (_req, res) => {
  res.status(503).json({
    error: "mcp_not_configured",
    message: "Configure OAuth 2.1 and the MCP Streamable HTTP transport before enabling this endpoint."
  });
});

app.use((_req, res) => {
  res.status(404).json({ ok: false, error: "not_found" });
});

app.use((error: unknown, _req: Request, res: Response, _next: NextFunction) => {
  const details = error as { type?: string; status?: number };
  if (details?.type === "entity.too.large") {
    res.status(413).json({ ok: false, error: "request_too_large" });
    return;
  }
  if (error instanceof SyntaxError) {
    res.status(400).json({ ok: false, error: "invalid_json" });
    return;
  }
  res.status(500).json({ ok: false, error: "internal_error" });
});

const server = app.listen(config.PORT, config.HOST, () => {
  console.log(`AI World Director MCP scaffold listening on ${config.HOST}:${config.PORT}`);
  console.log(`Public URL: ${config.PUBLIC_BASE_URL}/mcp`);
  console.log("MCP readiness: disabled until OAuth and relay are implemented.");
});

const shutdown = (signal: string) => {
  console.log(`Received ${signal}; shutting down MCP scaffold.`);
  server.close((error) => {
    if (error) {
      console.error("HTTP server shutdown failed:", error);
      process.exitCode = 1;
    }
  });
};

process.once("SIGTERM", () => shutdown("SIGTERM"));
process.once("SIGINT", () => shutdown("SIGINT"));
