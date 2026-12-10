import { command, computed } from "ccstate";
import {
  mcpConnectorsContract,
  type McpConnector,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  connectorAccountTargetKey,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { MCP_ELICITATION_MAX_INVOCATION_BYTES } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq } from "drizzle-orm";

import { conflict, notFound, resourceUnavailable } from "../../lib/error";
import { env } from "../../lib/env";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { startCustomConnectorAutomaticOAuthReauthorization$ } from "../services/custom-connector-oauth2.service";
import { db$ } from "../external/db";
import {
  chatConnectorExecutionReadPlan,
  chatConnectorExecutionFromRows,
} from "../services/chat-connector-execution";
import { runMcpConnectorList } from "../services/run-mcp-connectors.service";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  consumeMcpElicitation$,
  createMcpElicitation$,
} from "../services/mcp-elicitation.service";

const runMcpAuth$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    throw new Error("Run MCP connector route requires agent authentication");
  }
  return auth;
});
const runMcpScope$ = computed(async (get) => {
  const auth = get(runMcpAuth$);
  const scope = {
    orgId: auth.orgId,
    userId: auth.userId,
    runId: auth.runId,
    customConnectorSourceIds: auth.customConnectorSourceIds,
    builtinConnectorSourceIds: auth.builtinConnectorSourceIds,
  };
  if (!auth.capabilities.includes("connector-account:switch")) {
    return scope;
  }
  const query = chatConnectorExecutionReadPlan({
    orgId: auth.orgId,
    userId: auth.userId,
    kind: "run",
    runId: auth.runId,
  }).as("mcp_chat_accounts");
  const execution = chatConnectorExecutionFromRows(
    await get(db$).select().from(query),
  );
  return {
    ...scope,
    builtinConnectorSourceIds: Object.fromEntries(
      execution.selections.flatMap(({ target, connectionId }) => {
        return target.kind === "builtin"
          ? [[target.connectorSlug, connectionId]]
          : [];
      }),
    ),
    customConnectorSourceIds: Object.fromEntries(
      execution.selections.flatMap(({ target, connectionId }) => {
        return target.kind === "custom"
          ? [[target.customConnectorId, connectionId]]
          : [];
      }),
    ),
  };
});
const builtinMcpScope$ = computed(async (get) => {
  const scope = await get(runMcpScope$);
  return {
    orgId: scope.orgId,
    userId: scope.userId,
    runId: scope.runId,
    builtinConnectorSourceIds: scope.builtinConnectorSourceIds,
  };
});
const runMcpConnectors$ = runMcpConnectorList(runMcpScope$);
const builtinMcpConnectors$ = runMcpConnectorList(builtinMcpScope$);

const mcpElicitationFeatureContext$ =
  createUserFeatureSwitchContext(runMcpAuth$);
const mcpElicitationAccess$ = computed(async (get) => {
  const context = await get(mcpElicitationFeatureContext$);
  if (!isFeatureEnabled(FeatureSwitchKey.McpFormElicitation, context)) {
    return { kind: "disabled" as const };
  }
  const { orgId, userId, runId } = get(runMcpAuth$);
  const [run] = await get(db$)
    .select({ chatThreadId: activeAgentRuns.chatThreadId })
    .from(activeAgentRuns)
    .where(
      and(
        eq(activeAgentRuns.runId, runId),
        eq(activeAgentRuns.orgId, orgId),
        eq(activeAgentRuns.userId, userId),
        eq(activeAgentRuns.status, "running"),
      ),
    )
    .limit(1);
  if (!run?.chatThreadId) {
    return { kind: "unavailable" as const };
  }
  return {
    kind: "available" as const,
    owner: { orgId, userId, chatThreadId: run.chatThreadId },
    connectors: await get(runMcpConnectors$),
  };
});

function canUseElicitationConnector(
  connectors: readonly McpConnector[],
  binding: {
    readonly connectorTarget: ConnectorAccountTarget;
    readonly connectionId: string;
    readonly endpoint: string;
  },
) {
  const targetKey = connectorAccountTargetKey(binding.connectorTarget);
  return connectors.some((connector) => {
    return (
      connector.runtimeAvailable &&
      connector.connectionId === binding.connectionId &&
      connector.endpoint === binding.endpoint &&
      connectorAccountTargetKey(connector.target) === targetKey
    );
  });
}

const saveMcpElicitationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const body = await get(
      bodyResultOf(mcpConnectorsContract.createElicitation),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const access = await get(mcpElicitationAccess$);
    signal.throwIfAborted();
    if (access.kind === "disabled") {
      return resourceUnavailable("MCP forms are not enabled for this account");
    }
    return access.kind === "available" &&
      canUseElicitationConnector(access.connectors, body.data.invocation)
      ? set(createMcpElicitation$, access.owner, body.data, signal)
      : notFound("MCP tool is unavailable in this Chat");
  },
);

const consumeMcpElicitationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await get(
      bodyResultOf(mcpConnectorsContract.consumeElicitation),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const access = await get(mcpElicitationAccess$);
    signal.throwIfAborted();
    if (access.kind === "disabled") {
      return resourceUnavailable("MCP forms are not enabled for this account");
    }
    return access.kind === "available" &&
      canUseElicitationConnector(access.connectors, body.data.binding)
      ? set(consumeMcpElicitation$, access.owner, body.data, signal)
      : notFound("MCP elicitation is unavailable in this Chat");
  },
);

const listRunMcpConnectorsInner$ = computed(async (get) => {
  get(runMcpAuth$);
  const connectors = await get(runMcpConnectors$);
  return { status: 200 as const, body: { connectors: [...connectors] } };
});

const reauthorizeMcpOAuthInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "agent") {
      throw new Error(
        "Run MCP connector reauthorization route requires agent authentication",
      );
    }
    const body = await get(
      bodyResultOf(mcpConnectorsContract.reauthorizeOAuth),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const target = body.data.target;
    const scope = await get(runMcpScope$);
    signal.throwIfAborted();
    if (target.kind === "builtin") {
      const connectionId =
        scope.builtinConnectorSourceIds?.[target.connectorSlug];
      const descriptors = await get(builtinMcpConnectors$);
      signal.throwIfAborted();
      if (
        !connectionId ||
        !descriptors.some((connector) => {
          return (
            connector.target.kind === "builtin" &&
            connector.target.connectorSlug === target.connectorSlug &&
            connector.connectionId === connectionId
          );
        })
      ) {
        return conflict(
          "MCP reauthorization is unavailable for this run's account",
        );
      }
      const url = new URL(
        `/connectors/${encodeURIComponent(target.connectorSlug)}/reconnect/${encodeURIComponent(connectionId)}`,
        env("APP_URL"),
      );
      return {
        status: 200 as const,
        body: {
          kind: "reconnect" as const,
          connectionId,
          authorizationUrl: url.toString(),
        },
      };
    }
    const connectionId =
      scope.customConnectorSourceIds?.[target.customConnectorId];
    if (!connectionId) {
      return conflict("MCP OAuth reauthorization is unavailable for this run");
    }
    const result = await set(
      startCustomConnectorAutomaticOAuthReauthorization$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        connectorId: target.customConnectorId,
        connectionId,
        scopes: body.data.scopes,
      },
      signal,
    );
    if ("status" in result) {
      return result;
    }
    return {
      status: 200 as const,
      body: { ...result, kind: "oauth" as const },
    };
  },
);

export const mcpConnectorsRoutes: readonly RouteEntry[] = [
  {
    route: mcpConnectorsContract.createElicitation,
    requestBodyPolicy: {
      maxBytes: MCP_ELICITATION_MAX_INVOCATION_BYTES + 1024,
      tooLargeMessage: "MCP elicitation request is too large",
    },
    handler: authRoute(
      {
        accept: ["agent"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:read",
      },
      saveMcpElicitationInner$,
    ),
  },
  {
    route: mcpConnectorsContract.consumeElicitation,
    requestBodyPolicy: {
      maxBytes: MCP_ELICITATION_MAX_INVOCATION_BYTES,
      tooLargeMessage: "MCP elicitation answer is too large",
    },
    handler: authRoute(
      {
        accept: ["agent"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:read",
      },
      consumeMcpElicitationInner$,
    ),
  },
  {
    route: mcpConnectorsContract.list,
    handler: authRoute(
      {
        accept: ["agent"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:read",
      },
      listRunMcpConnectorsInner$,
    ),
  },
  {
    route: mcpConnectorsContract.reauthorizeOAuth,
    handler: authRoute(
      {
        accept: ["agent"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:write",
      },
      reauthorizeMcpOAuthInner$,
    ),
  },
];
