import { mcpConnectContract } from "@okouai/api-contracts/contracts/mcp-connect";
import { mcpConnectorRoutes } from "./mcp-connector";
import { mcpRemoteRoutes, mcpDialerRoutes } from "./mcp-remote";
import { transcribeContract } from "@okouai/api-contracts/contracts/transcribe";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { chatThreadCreateRoutes } from "./chat-threads-create";
import { uploadsPrepareRoutes } from "./uploads-prepare";
import { uploadsCompleteRoutes } from "./uploads-complete";
import { transcribeRoutes } from "./transcribe";
import { threadSnapshotResponse } from "../external/mcp-thread-snapshot";
import { mcpThreadSnapshotContract } from "@okouai/api-contracts/contracts/mcp-chat-snapshots";
import { env } from "../../lib/env";
import { httpError } from "../../lib/error";
import { downloadS3Buffer$ } from "../external/s3";
import { getChatThreadSnapshot } from "../services/chat-thread-event.service";
import { isOwnedChatThreadSnapshotObjectKey } from "../services/chat-thread-snapshot-object";
import { randomUUID } from "node:crypto";
import { mcpChatCommandContract } from "@okouai/api-contracts/contracts/mcp-chat-tools";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import {
  chatThreadEventsContract,
  chatThreadModelSelectionContract,
  chatThreadRenameContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { mcpProjectChatSearchContract } from "@okouai/api-contracts/contracts/mcp-chat-search";
import { mcpServerContract } from "@okouai/api-contracts/contracts/mcp-server";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { runsCancelContract } from "@okouai/api-contracts/contracts/run-routes";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import type { AppRoute } from "@okouai/api-contracts/contracts/trpc-contract";
import { command, computed } from "ccstate";
import { createAppWithRoutes } from "../../app-factory-core";
import {
  clerkMcpEnabled,
  MCP_DEFAULT_SCOPES,
} from "../../lib/mcp-server-config";
import { PREVIEW_BYPASS_HEADER } from "../../lib/preview-automation-bypass";
import { clerkMcpGrant$, request$ } from "../context/hono";
import { bodyResultOf, queryOf } from "../context/request";
import { requestIO } from "../context/request-io";
import { captureFirstMcpAuthorization$ } from "../services/mcp-attribution.service";
import {
  organizationAuthContext$,
  requiredAuthContext$,
  setAuthContext$,
} from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import {
  verifyClerkOAuthAccessToken,
  clerkMcpMetadata,
} from "../external/clerk";
import { mcpEndpoint, type McpEndpoint } from "../external/clerk-mcp";
import { serveMcpRequest } from "../external/mcp-server";
import { createOAuthChatRealtimeToken$ } from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import { getMemberRoleAndUpdateCache$ } from "../services/auth.service";
import { mcpChatSearch } from "../services/mcp-chat-search.service";
import { awaitWithSignal, settle } from "../utils";
import {
  readAcceptedChatInputReceipt$,
  recallChatEvent$,
} from "../services/chat-events.command";
import { sendValidatedChatEvent$ } from "./chat-events";
import { projectRoutes } from "./projects";
import { chatThreadRoutes } from "./chat-threads";
import { meThirdPartySubscriptionsListRoutes } from "./me-model-providers-list";
import { runModelsRoutes } from "./run-models";
import { runsCancelRoutes } from "./runs-cancel";

const searchInput$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(mcpProjectChatSearchContract.search));
  return { userId: auth.userId, orgId: auth.orgId, ...query };
});
const search$ = mcpChatSearch(searchInput$);
const searchResponse$ = computed(async (get) => {
  const result = await get(search$);
  return { status: 200 as const, body: result };
});

const mcpSendBody$ = bodyResultOf(mcpChatCommandContract.send);
const mcpRevokeBody$ = bodyResultOf(mcpChatCommandContract.revoke);

const mcpSendChat$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(mcpSendBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const {
    threadId,
    projectId,
    prompt = "(see message parts)",
    model,
    userMessage,
  } = body.data;
  const eventId = body.data.clientEventId ?? randomUUID();
  const response = await set(
    sendValidatedChatEvent$,
    {
      projectId,
      requireVisibleThread: true,
      data: {
        threadId,
        prompt,
        model,
        clientEventId: eventId,
        // A keyed first send needs a stable thread as well as a stable input.
        clientThreadId:
          threadId === undefined ? body.data.clientEventId : undefined,
        userMessage: userMessage ?? {
          version: 1,
          parts: [{ type: "text", text: prompt }],
        },
        hasTextContent: true,
      },
    },
    signal,
  );
  if (response.status !== 201) {
    return response;
  }
  const receipt =
    body.data.clientEventId && "replayed" in response && response.replayed
      ? await set(
          readAcceptedChatInputReceipt$,
          response.body.threadId,
          eventId,
          signal,
        )
      : response;
  return receipt.status === 201
    ? { ...receipt, body: { ...receipt.body, eventId } }
    : receipt;
});

const mcpRevokeChat$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(mcpRevokeBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  // The canonical recall command authorizes the thread and then recalls its event.
  return await set(
    recallChatEvent$,
    {
      threadId: body.data.threadId,
      revokesEventId: body.data.eventId,
    },
    signal,
  );
});

const mcpThreadSnapshot$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { userId, orgId } = get(organizationAuthContext$);
    const snapshot = await get(getChatThreadSnapshot({ userId, orgId }));
    signal.throwIfAborted();
    if (!snapshot) {
      return {
        status: 200 as const,
        body: { chatThreads: [], latestEventId: null, latestSeqId: null },
      };
    }
    if (
      !isOwnedChatThreadSnapshotObjectKey(snapshot.objectKey, userId, orgId)
    ) {
      throw new Error("Invalid chat thread snapshot object key");
    }
    const compressed = await set(
      downloadS3Buffer$,
      { bucket: env("R2_USER_STORAGES_BUCKET_NAME"), key: snapshot.objectKey },
      signal,
    );
    signal.throwIfAborted();
    return await threadSnapshotResponse(compressed, snapshot, signal);
  },
);

const realtimeUnauthorized = httpError(
  401,
  "UNAUTHORIZED",
  "Authentication required",
);

const mcpRealtimeToken$ = command(async ({ set }, signal: AbortSignal) => {
  const auth = await set(
    requiredAuthContext$,
    { oauthScope: "okou:chat:read" },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in auth || auth.tokenType !== "oauth") {
    return realtimeUnauthorized;
  }

  set(setAuthContext$, auth);
  const token = await set(
    createOAuthChatRealtimeToken$,
    auth.userId,
    auth.orgId,
    auth.expiresAt * 1000,
    signal,
  );
  return token === null
    ? realtimeUnauthorized
    : { status: 200 as const, body: token };
});

// The project and chat reads reuse canonical routes in the scoped MCP slice.
const toolContracts: ReadonlySet<AppRoute> = Object.freeze(
  new Set([
    ...Object.values(mcpConnectContract),
    chatThreadsContract.create,
    mcpChatCommandContract.realtimeToken,
    uploadsContract.preparePrivate,
    uploadsContract.complete,
    transcribeContract.playback,
    projectsContract.list,
    projectsContract.threads,
    runModelsMainContract.list,
    thirdPartySubscriptionsMainContract.list,
    mcpThreadSnapshotContract.get,
    chatThreadsContract.events,
    chatThreadsContract.indicators,
    chatThreadEventsContract.snapshot,
    chatThreadEventsContract.rows,
    mcpProjectChatSearchContract.search,
    chatThreadActivitySummaryContract.summarize,
    chatInputStatusContract.get,
    mcpChatCommandContract.send,
    mcpChatCommandContract.revoke,
    chatThreadRenameContract.rename,
    chatThreadModelSelectionContract.update,
    runsCancelContract.cancel,
  ]),
);
const toolRoutes = [
  ...chatThreadCreateRoutes,
  { route: mcpChatCommandContract.realtimeToken, handler: mcpRealtimeToken$ },
  ...mcpConnectorRoutes,
  ...mcpRemoteRoutes,
  ...uploadsPrepareRoutes,
  ...uploadsCompleteRoutes,
  ...transcribeRoutes,
  ...projectRoutes,
  ...runModelsRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...chatThreadRoutes,
  {
    route: mcpThreadSnapshotContract.get,
    handler: authRoute(
      {
        requireOrganization: true,
        agentAccess: true,
        oauthScope: "okou:chat:read",
      },
      mcpThreadSnapshot$,
    ),
  },
  {
    route: mcpChatCommandContract.send,
    handler: authRoute(
      {
        requireOrganization: true,
        agentAccess: true,
        oauthScope: "okou:chat:send",
      },
      mcpSendChat$,
    ),
  },
  {
    route: mcpChatCommandContract.revoke,
    handler: authRoute(
      {
        requireOrganization: true,
        agentAccess: true,
        oauthScope: "okou:run:cancel",
      },
      mcpRevokeChat$,
    ),
  },
  ...runsCancelRoutes,
  {
    route: mcpProjectChatSearchContract.search,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
        oauthScope: "okou:chat:read",
      },
      searchResponse$,
    ),
  },
].filter((entry) => {
  return toolContracts.has(entry.route);
});

function unavailable() {
  return Response.json(
    {
      error: "temporarily_unavailable",
      error_description: "MCP is temporarily unavailable",
    },
    { status: 503, headers: { "Cache-Control": "no-store" } },
  );
}

function challenge(metadataUrl: string, error?: "invalid_token"): Response {
  const fields = [
    `resource_metadata="${metadataUrl}"`,
    `scope="${MCP_DEFAULT_SCOPES.join(" ")}"`,
    ...(error ? [`error="${error}"`] : []),
  ];
  return Response.json(
    { error: error ?? "unauthorized" },
    {
      status: 401,
      headers: {
        "WWW-Authenticate": `Bearer ${fields.join(", ")}`,
        "Cache-Control": "no-store",
      },
    },
  );
}

const metadata$ = computed((get) => {
  const config = mcpEndpoint(get(request$).url);
  if (config instanceof Response) {
    return config;
  }
  if (!config) {
    return unavailable();
  }
  return Response.json(
    clerkMcpEnabled()
      ? clerkMcpMetadata(config.resource, config.issuer, MCP_DEFAULT_SCOPES)
      : {
          resource: config.resource,
          authorization_servers: [config.issuer],
          scopes_supported: [...MCP_DEFAULT_SCOPES],
          bearer_methods_supported: ["header"],
          resource_name: "Okou MCP",
        },
    { headers: { "Cache-Control": "no-store" } },
  );
});

async function legacyMcpGrant(
  original: Request,
  config: McpEndpoint,
  signal: AbortSignal,
) {
  const authorization = original.headers.get("authorization");
  if (!authorization) {
    return challenge(config.metadataUrl);
  }
  const token = /^Bearer ([^\s,]+)$/iu.exec(authorization)?.[1];
  if (!token) {
    return challenge(config.metadataUrl, "invalid_token");
  }
  const verified = await settle(
    awaitWithSignal(verifyClerkOAuthAccessToken(token, config), signal),
    signal,
  );
  if (!verified.ok) {
    return unavailable();
  }
  if (!verified.value) {
    return challenge(config.metadataUrl, "invalid_token");
  }
  return { principal: verified.value, authInfo: undefined };
}

const mcpRequest$ = command(async ({ get, set }, signal: AbortSignal) => {
  const original = get(request$).raw;
  const config = mcpEndpoint(original.url);
  if (config instanceof Response) {
    return config;
  }
  if (!config) {
    return unavailable();
  }
  const grant = clerkMcpEnabled()
    ? get(clerkMcpGrant$)
    : await legacyMcpGrant(original, config, signal);
  if (!grant) {
    return Response.json({ error: "access_denied" }, { status: 403 });
  }
  if (grant instanceof Response) {
    return grant;
  }
  const { principal } = grant;
  const membership = await settle(
    set(
      getMemberRoleAndUpdateCache$,
      principal.orgId,
      principal.userId,
      signal,
    ),
    signal,
  );
  if (!membership.ok) {
    return unavailable();
  }
  if (membership.value.kind !== "member") {
    return grant.authInfo
      ? Response.json({ error: "access_denied" }, { status: 403 })
      : challenge(config.metadataUrl, "invalid_token");
  }
  const orgRole = membership.value.role;
  const response = await serveMcpRequest(
    new Request(original, { signal }),
    {
      scopes: principal.scopes,
      authInfo: grant.authInfo,
      requestWebApi: async (webRequest, operationSignal) => {
        const headers = new Headers(webRequest.headers);
        for (const name of [PREVIEW_BYPASS_HEADER, "cookie"]) {
          const value = original.headers.get(name);
          if (value) {
            headers.set(name, value);
          }
        }
        // In-process dispatch retains scoped OAuth authentication and native
        // validation and ownership.
        const app = createAppWithRoutes({
          routes: toolRoutes,
          mcpToolAuth: { tokenType: "oauth", ...principal, orgRole },
          signal: operationSignal,
        });
        return await app.fetch(new Request(webRequest, { headers }));
      },
    },
    signal,
  );
  signal.throwIfAborted();
  // The first accepted POST proves the client redeemed its grant. Discovery
  // and the app's identity check both happen before consent can be denied.
  if (original.method === "POST" && response.ok) {
    requestIO().telemetry(
      set(
        captureFirstMcpAuthorization$,
        principal.userId,
        principal.clientId,
        signal,
      ),
    );
  }
  return response;
});

export const mcpServerRoutes: readonly RouteEntry[] = [
  ...mcpDialerRoutes,
  { route: mcpServerContract.metadata, handler: metadata$ },
  { route: mcpServerContract.request, handler: mcpRequest$ },
  { route: mcpServerContract.get, handler: mcpRequest$ },
  { route: mcpServerContract.delete, handler: mcpRequest$ },
];
