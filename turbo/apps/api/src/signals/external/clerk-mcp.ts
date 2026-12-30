import { authContract } from "@okouai/api-contracts/contracts/auth";
import { mcpServerContract } from "@okouai/api-contracts/contracts/mcp-server";
import type { Handler } from "hono";
import { parseAccept } from "hono/utils/accept";
import { httpError, providerUnavailable } from "../../lib/error";
import { env } from "../../lib/env";
import {
  clerkMcpEnabled,
  DEBUG_MCP_RESOURCE,
  MCP_DEFAULT_SCOPES,
  mcpServerConfig,
} from "../../lib/mcp-server-config";
import { matchClerkMcpResource, serveClerkMcp } from "./clerk";

export interface McpEndpoint {
  readonly resource: string;
  readonly issuer: string;
  readonly metadataUrl: string;
  readonly requireResourceBinding: boolean;
}

// Discovery, the OAuth challenge and token validation must agree on the
// resource that the client contacted. Never infer an audience from a Host header.
export function mcpEndpoint(
  requestUrl: string,
): McpEndpoint | Response | undefined {
  const config = mcpServerConfig();
  if (!config) {
    return undefined;
  }
  const resource = matchClerkMcpResource(config.resources, requestUrl);
  if (!resource) {
    return new Response(null, {
      status: 421,
      headers: { "Cache-Control": "no-store" },
    });
  }
  return {
    resource,
    issuer: config.issuer,
    requireResourceBinding: resource !== config.resource,
    metadataUrl: new URL("/.well-known/oauth-protected-resource/mcp", resource)
      .href,
  };
}

// Clerk grants refresh tokens independently of the challenge.
const challengeScopes = MCP_DEFAULT_SCOPES.filter((scope) => {
  return scope !== "offline_access";
});

function isBrowserNavigation({ method, headers }: Request): boolean {
  if (
    method !== "GET" ||
    headers.get("sec-fetch-dest") !== "document" ||
    headers.has("authorization") ||
    headers.has("mcp-protocol-version") ||
    headers.has("mcp-session-id") ||
    headers.has("last-event-id")
  ) {
    return false;
  }
  const accepted = parseAccept(headers.get("accept")?.toLowerCase() ?? "");
  return (
    accepted.some(({ type, q }) => {
      return type === "text/html" && q > 0;
    }) &&
    !accepted.some(({ type, q }) => {
      return type === "text/event-stream" && q > 0;
    })
  );
}

function setupPage(requestUrl: string) {
  const destination = new URL("https://www.okou.ai/mcp");
  const source = new URL(requestUrl);
  // Keep campaign attribution on the short link without forwarding credentials.
  if (source.origin === "https://okou.ai") {
    for (const key of [
      "utm_source",
      "utm_medium",
      "utm_campaign",
      "utm_term",
      "utm_content",
      "utm_id",
    ]) {
      const value = source.searchParams.get(key);
      if (value) {
        destination.searchParams.set(key, value);
      }
    }
  }
  return destination.href;
}

// Wrap only the registered MCP route handlers. In particular native OAuth,
// browser sessions and ordinary API requests never enter this adapter.
export function withClerkMcp(path: string, handler: Handler): Handler {
  const debug = path === authContract.debugMcp.path;
  if (!debug && path !== mcpServerContract.request.path) {
    return handler;
  }
  return async (context, next) => {
    // Keep the setup page public across both OAuth modes. The site picks the locale.
    if (!debug && isBrowserNavigation(context.req.raw)) {
      context.header("Cache-Control", "no-store");
      return context.redirect(setupPage(context.req.url), 302);
    }
    if (!clerkMcpEnabled()) {
      return await handler(context, next);
    }
    context.header("Cache-Control", "no-store");
    const endpoint = debug
      ? {
          resource: DEBUG_MCP_RESOURCE,
          issuer: env("MCP_OAUTH_ISSUER"),
          requireResourceBinding: true,
        }
      : mcpEndpoint(context.req.url);
    if (endpoint instanceof Response) {
      return endpoint;
    }
    const response = endpoint?.issuer
      ? await serveClerkMcp(
          context,
          {
            resourceUrl: endpoint.resource,
            issuer: endpoint.issuer,
            requireResourceBinding: endpoint.requireResourceBinding,
            debug,
            challengeScopes: debug ? ["okou:debug:read"] : challengeScopes,
          },
          async () => {
            return (await handler(context, next)) ?? context.res;
          },
        )
      : undefined;
    if (!response) {
      return context.json(
        providerUnavailable("OAuth verification is temporarily unavailable")
          .body,
        503,
      );
    }
    // The identity probe keeps the API error contract. Debug serves the
    // public MCP challenge at its own origin.
    if (debug && response.status === 401) {
      return context.json(
        httpError(401, "UNAUTHORIZED", "Not authenticated").body,
        401,
      );
    }
    return response;
  };
}
