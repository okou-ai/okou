import { command, computed, type Computed } from "ccstate";
import { and, eq, gt, inArray, isNull, or, sql } from "drizzle-orm";
import type { ToolConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
  connectorToolRoutes as routes,
} from "@okouai/db/runtime/connector-catalog";
import { db$ } from "../external/db";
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

// Mirror chatConnectorExecutionFromRows, including its first eligible fallback.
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
}

// Check the live account and authorization in one snapshot just before the call.
// Every permission edit changes the route revision, including a reset.
export const canDispatchTool$ = command(
  async (
    { get },
    { owner, view, threadId, expiresAt, stateRevision }: Dispatch,
  ) => {
    const now = nowDateSql(sql`(statement_timestamp() AT TIME ZONE 'UTC')`);
    const [row] = await get(db$)
      .select({ id: connectors.id })
      .from(routes)
      .innerJoin(
        connectorCatalog,
        eq(connectorCatalog.hash, routes.catalogHash),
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
      .where(
        and(
          groupCondition(owner),
          eq(routes.mode, "tools"),
          eq(routes.catalogHash, view.catalogHash),
          eq(routes.generation, view.generation),
          eq(routes.revision, view.revision),
          eq(routes.binding, currentBinding(owner)),
          eq(connectorCatalog.rollout, "active"),
          eq(connectorCatalog.revision, view.epoch),
          sql`${connectors.updatedAt}::text=${stateRevision}`,
          or(
            isNull(connectors.tokenExpiresAt),
            gt(connectors.tokenExpiresAt, now),
          ),
          threadId
            ? eq(activeAgentRuns.chatThreadId, threadId)
            : isNull(activeAgentRuns.chatThreadId),
          expiresAt
            ? sql`${now}<${expiresAt.toISOString()}::timestamp`
            : undefined,
          selectedAccount(owner),
        ),
      );
    return Boolean(row);
  },
);
