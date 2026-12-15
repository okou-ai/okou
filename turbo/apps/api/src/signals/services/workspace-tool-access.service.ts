import { command, computed, type Computed } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import type { ToolConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
  connectorToolRoutes as routes,
} from "@okouai/db/runtime/connector-catalog";
import {
  mcpDispatchReceipts,
  mcpElicitations,
} from "@okouai/db/schema/mcp-elicitation";
import { db$, writeDb$ } from "../external/db";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDateSql } from "../../lib/time";
import { chatConnectorExecutionReadPlan } from "./chat-connector-execution";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import {
  currentBinding,
  groupCondition,
  workspaceServices,
  type ToolOwner,
  type ToolView,
} from "./connector-tool-route";
import { formOwner } from "./workspace-tool-form.service";
import { digest } from "./workspace-mcp";

interface Run {
  orgId: string;
  userId: string;
  runId: string;
  builtinConnectorSourceIds?: Readonly<Record<string, string>>;
}
export interface ToolRun extends ToolOwner {
  runId: string;
  connectionId: string;
  liveSelection: boolean;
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

export function runToolConnectors(scope$: Computed<Promise<Run>>) {
  return computed(async (get): Promise<ToolConnector[]> => {
    const scope = await get(scope$);
    const ids = scope.builtinConnectorSourceIds ?? {};
    const accounts = Object.entries(ids).flatMap(([slug, id]) => {
      return workspaceServices.has(slug) ? [id] : [];
    });
    if (!accounts.length) {
      return [];
    }
    const rows = await get(db$)
      .select({
        slug: routes.slug,
        id: connectors.id,
        name: connectorCatalogEntries.label,
      })
      .from(routes)
      .innerJoin(activeAgentRuns, running(scope))
      .innerJoin(
        connectorCatalog,
        and(
          eq(connectorCatalog.schemaVersion, 5),
          eq(connectorCatalog.rollout, "active"),
          eq(connectorCatalog.hash, routes.catalogHash),
        ),
      )
      .innerJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.hash, routes.catalogHash),
          eq(connectorCatalogEntries.slug, routes.slug),
        ),
      )
      .innerJoin(
        connectors,
        and(
          owned(scope),
          eq(connectors.connectorSlug, routes.slug),
          inArray(connectors.id, accounts),
        ),
      )
      .where(
        and(
          eq(routes.orgId, scope.orgId),
          eq(routes.userId, scope.userId),
          eq(routes.mode, "tools"),
          eq(
            routes.binding,
            currentBinding({
              orgId: scope.orgId,
              userId: scope.userId,
              slug: connectorCatalogEntries.slug,
            }),
          ),
        ),
      );
    return rows.flatMap(({ slug, id, name }): ToolConnector[] => {
      return ids[slug] === id
        ? [
            {
              slug,
              target: { kind: "builtin", connectorSlug: slug },
              connectionId: id,
              displayName: name,
              transport: "okou",
              runtimeAvailable: true,
              connectionStatus: "connected",
              reconnectReason: null,
              missingRequiredFields: [],
              configuredFieldKeys: [],
            },
          ]
        : [];
    });
  });
}

export const runningToolAccount$ = command(async ({ get }, owner: ToolRun) => {
  const [row] = await get(db$)
    .select({ chatThreadId: activeAgentRuns.chatThreadId })
    .from(activeAgentRuns)
    .innerJoin(
      connectors,
      and(
        owned(owner),
        eq(connectors.id, owner.connectionId),
        eq(connectors.connectorSlug, owner.slug),
      ),
    )
    .where(running(owner));
  return row;
});

// Re-read selection in the claim statement. The order mirrors
// chatConnectorExecutionFromRows, including the first eligible fallback.
function selectedAccount(owner: ToolRun) {
  if (!owner.liveSelection) {
    return sql`true`;
  }
  const plan = chatConnectorExecutionReadPlan(
    { ...owner, kind: "run" },
    owner.slug,
  );
  return sql`(select connection_id from (${plan}) as choices where enabled
    order by (connection_id=connector_id) desc nulls last,is_default desc limit 1)=${owner.connectionId}`;
}

interface Dispatch {
  readonly owner: ToolRun;
  readonly view: ToolView;
  readonly threadId: string | null;
  readonly expiresAt: Date | null;
  readonly stateRevision: string;
  readonly operationId: string;
  readonly requestId?: string;
  readonly providerResume: boolean;
  readonly inputDigest: string;
}

// Linearization point for dispatch. A receipt survives network failure, form
// expiry and process exit. Only an authenticated provider continuation may
// claim another round of the same operation.
export const claimToolDispatch$ = command(
  async ({ set }, args: Dispatch, signal: AbortSignal) => {
    const { owner, view, threadId, requestId, operationId } = args;
    const now = nowDateSql(sql`(statement_timestamp() AT TIME ZONE 'UTC')`);
    const form =
      requestId && threadId
        ? sql`exists(select 1 from ${mcpElicitations}
    where ${formOwner({ ...owner, chatThreadId: threadId }, requestId)} and operation_id=${operationId} and encrypted_answer is not null)`
        : sql`true`;
    const receiptId = args.providerResume ? requestId : operationId;
    if (!receiptId) {
      return false;
    }
    const ownerDigest = digest([
      owner.orgId,
      owner.userId,
      owner.slug,
      owner.connectionId,
      threadId,
    ]);
    signal.throwIfAborted();
    const [receipt] = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(sql`
    with admitted as materialized (
      select 1 from ${routes} join ${connectorCatalog} on ${connectorCatalog.hash}=${routes.catalogHash}
      join ${activeAgentRuns} on ${running(owner)}
      join ${connectors} on ${owned(owner)} and ${connectors.id}=${owner.connectionId} and ${connectors.connectorSlug}=${owner.slug}
      where ${groupCondition(owner)} and ${routes.mode}='tools' and ${routes.catalogHash}=${view.catalogHash}
        and ${routes.generation}=${view.generation} and ${routes.revision}=${view.revision}
        and ${routes.binding}=${currentBinding(owner)}
        and ${connectorCatalog.rollout}='active' and ${connectorCatalog.revision}=${view.epoch}
        and ${connectors.updatedAt}::text=${args.stateRevision}
        and (${connectors.tokenExpiresAt} is null or ${connectors.tokenExpiresAt}>${now})
        and ${activeAgentRuns.chatThreadId} is not distinct from ${threadId}::uuid
        and ${args.expiresAt ? sql`${now}<${args.expiresAt.toISOString()}::timestamp` : sql`true`}
        and ${selectedAccount(owner)} and ${form}
      for share of ${routes},${connectorCatalog},${connectors},${activeAgentRuns}
    ) insert into ${mcpDispatchReceipts}(id,owner_digest,input_digest)
       select ${receiptId},${ownerDigest},${args.inputDigest} from admitted on conflict do nothing returning id`),
    );
    return Boolean(receipt);
  },
);
