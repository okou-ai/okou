import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  workspaceMcpService,
  workspaceMcpOnly,
} from "./google-workspace-access";
import { currentCatalogSchema } from "./connector-catalog-columns";
import { array, string } from "zod";
import type { CatalogMcp } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { command } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { toolRulesWhere } from "./connector-tool-policy";
import { isOriginalGoogleOAuthClient } from "./connector-oauth-request.service";
import { chatConnectorExecutionReadPlan } from "./chat-connector-execution";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import {
  currentBinding,
  matchingToolPolicy,
  toolPolicyCondition,
  type ToolOwner,
} from "./connector-tool-route";
interface Run {
  orgId: string;
  userId: string;
  runId: string;
}
export interface ToolRun extends ToolOwner {
  runId: string;
  connectionId: string;
  readonly allowThreadlessRun?: true;
}

function running(owner: Run) {
  return and(
    eq(activeAgentRuns.orgId, owner.orgId),
    eq(activeAgentRuns.userId, owner.userId),
    eq(activeAgentRuns.runId, owner.runId),
    eq(activeAgentRuns.status, "running"),
  );
}
function owned(run: Run) {
  return and(
    eq(connectors.orgId, run.orgId),
    eq(connectors.userId, run.userId),
    eq(connectors.needsReconnect, false),
    memberConnectorAccountAllowedSql(),
  );
}

// Mirror chatConnectorExecutionFromRows, including its first eligible fallback.
function selectedAccount(owner: ToolRun) {
  const plan = chatConnectorExecutionReadPlan(
    { ...owner, kind: "run" },
    owner.slug,
  );
  const selected = sql`(select connection_id from (${plan}) as choices where enabled
    order by (connection_id=connector_id) desc nulls last,is_default desc limit 1)=${owner.connectionId}`;
  return owner.allowThreadlessRun
    ? sql`(${activeAgentRuns.chatThreadId} is null or ${selected})`
    : selected;
}

const scopeList = array(string());
const grantColumns = Object.freeze({
  permission: grants.permission,
  action: grants.action,
  expiresAt: grants.expiresAt,
});

function protectedServers(mcp: CatalogMcp) {
  return mcp.servers.flatMap(({ id, endpoint, toolPermissions }) => {
    return toolPermissions ? [{ id, endpoint, toolPermissions }] : [];
  });
}

export interface ToolView {
  servers: ReturnType<typeof protectedServers>;
  binding: string;
  catalogHash: string;
}

export const toolApprovalMatches$ = command(
  async (
    { get },
    slug: string,
    approved: Pick<ToolView, "binding" | "catalogHash">,
    view: ToolView,
    signal: AbortSignal,
  ) => {
    if (approved.binding !== view.binding) {
      return false;
    }
    if (approved.catalogHash === view.catalogHash) {
      return true;
    }
    const policy = matchingToolPolicy(
      slug,
      approved.catalogHash,
      view.catalogHash,
    ).as("matching_policy");
    const [match] = await get(db$).select({ slug: policy.slug }).from(policy);
    signal.throwIfAborted();
    return !!match;
  },
);

// Credential lookups bind the selected account and endpoint. Only approval
// requests need a grant, and neither path needs tool descriptions or HTTP rules.
export const runningToolAccount$ = command(
  async (
    { get, set },
    owner: ToolRun,
    name: string | undefined,
    signal: AbortSignal,
  ) => {
    if (
      workspaceMcpService(owner.slug) &&
      !workspaceMcpOnly(
        await set(
          loadUserFeatureSwitchContext$,
          owner.orgId,
          owner.userId,
          signal,
        ),
        owner.slug,
      )
    ) {
      return null;
    }
    const [row] = await get(db$)
      .select({
        mcp: connectorCatalogEntries.mcp,
        catalogHash: connectorCatalog.hash,
        binding: currentBinding(owner).mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
        chatThreadId: activeAgentRuns.chatThreadId,
        externalId: connectors.externalId,
        methodId: connectors.authMethod,
        oauthClientId: connectors.oauthClientId,
        methods: connectorCatalogEntries.authMethods,
        grantedScopes: connectors.oauthGrantedScopes,
        email: connectors.externalEmail,
        grant: grantColumns,
      })
      .from(connectorCatalog)
      .innerJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.hash, connectorCatalog.hash),
          eq(connectorCatalogEntries.slug, owner.slug),
          toolPolicyCondition,
        ),
      )
      .innerJoin(activeAgentRuns, running(owner))
      .innerJoin(
        connectors,
        and(
          owned(owner),
          eq(connectors.id, owner.connectionId),
          eq(connectors.connectorSlug, owner.slug),
        ),
      )
      .leftJoin(
        grants,
        name === undefined
          ? sql`false`
          : and(
              toolRulesWhere(owner),
              name === "forward" && isGmailConnector(owner.slug)
                ? and(
                    inArray(grants.permission, ["forward", "messages.send"]),
                    eq(grants.action, "deny"),
                  )
                : eq(grants.permission, name),
            ),
      )
      .where(and(currentCatalogSchema, selectedAccount(owner)));
    signal.throwIfAborted();
    if (!row?.mcp || !row.binding || !row.externalId) {
      return null;
    }
    // A Run can outlive a Gmail reconnect or a catalog promotion. Recheck
    // the current grant at admission even if the Run still lists this tool.
    if (
      owner.slug === "gmail" &&
      !isOriginalGoogleOAuthClient(row.oauthClientId)
    ) {
      return null;
    }
    const method = row.methods.find(({ id }) => {
      return id === row.methodId;
    });
    // Recheck the effective scopes after any refresh. Identity email is
    // optional and does not grant access to a Workspace resource.
    const scopes =
      row.grantedScopes === null
        ? []
        : scopeList.parse(JSON.parse(row.grantedScopes));
    if (
      method?.grant.kind !== "auth-code" ||
      method.access.kind !== "refresh-token" ||
      method.grant.scopes?.some((scope) => {
        return (
          scope !== "https://www.googleapis.com/auth/userinfo.email" &&
          !scopes.includes(scope)
        );
      })
    ) {
      return null;
    }
    return {
      view: {
        servers: protectedServers(row.mcp),
        binding: row.binding,
        catalogHash: row.catalogHash,
      },
      chatThreadId: row.chatThreadId,
      email: row.email,
      grant: row.grant,
    };
  },
);
