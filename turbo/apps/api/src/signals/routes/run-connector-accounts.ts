import { organizationAuthContext$ } from "../auth/auth-context";
import { setResHeader$ } from "../context/hono";
import { db$ } from "../external/db";
import { setChatConnectorCurrent$ } from "../services/chat-connector-access.service";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { connectorAccountTargetKey } from "@okouai/api-contracts/contracts/connector-accounts";

import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import {
  connectorCatalog,
  connectorCatalogEntries,
  connectorToolRoutes,
} from "@okouai/db/runtime/connector-catalog";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { and, eq } from "drizzle-orm";
import { command, computed } from "ccstate";

import { badRequestMessage, notFound } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { nowDate } from "../../lib/time";
import { activeMemberGrantCondition } from "../services/member-connector-selection";
import {
  type MemberRoute,
  memberRoute,
  toolRouteSelection,
  workspaceServices,
} from "../services/connector-tool-route";
import type { RouteEntry } from "../route-entry";

import {
  chatConnectorExecutionReadPlan,
  chatConnectorExecutionFromRows,
} from "../services/chat-connector-execution";
import { publishChatThreadDetailChangedSafely } from "../external/realtime";

const identity$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  return Promise.resolve({ orgId: auth.orgId, userId: auth.userId });
});
const missing = notFound("Chat connector account access is unavailable");
const run$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    throw new Error("Run account operation requires Run authentication");
  }
  const [run] = await get(db$)
    .select({
      runId: activeAgentRuns.runId,
      chatThreadId: chatThreads.id,
    })
    .from(activeAgentRuns)
    .innerJoin(
      chatThreads,
      and(
        eq(chatThreads.id, activeAgentRuns.chatThreadId),
        eq(chatThreads.orgId, activeAgentRuns.orgId),
        eq(chatThreads.userId, auth.userId),
      ),
    )
    .where(
      and(
        eq(activeAgentRuns.runId, auth.runId),
        eq(activeAgentRuns.orgId, auth.orgId),
        eq(activeAgentRuns.userId, auth.userId),
        eq(activeAgentRuns.status, "running"),
      ),
    )
    .limit(1);
  return run ?? null;
});
const inventory$ = computed(async (get) => {
  const run = await get(run$);
  if (!run) {
    return null;
  }
  const query = chatConnectorExecutionReadPlan({
    ...(await get(identity$)),
    kind: "chat",
    chatThreadId: run.chatThreadId,
  }).as("run_chat_accounts");
  const result = chatConnectorExecutionFromRows(
    await get(db$).select().from(query),
  );
  const current = new Map(
    result.selections.map((selection) => {
      return [
        connectorAccountTargetKey(selection.target),
        selection.connectionId,
      ];
    }),
  );
  const ownedTargets = new Map(
    result.accounts.map((account) => {
      return [connectorAccountTargetKey(account.target), account.target];
    }),
  );
  const owner = await get(identity$);
  const rules = await get(db$)
    .select({
      connectorSlug: connectorPermissionGrants.connectorSlug,
      toolOrigin: connectorPermissionGrants.toolOrigin,
      customConnectorId: connectorPermissionGrants.customConnectorId,
      permission: connectorPermissionGrants.permission,
      action: connectorPermissionGrants.action,
      expiresAt: connectorPermissionGrants.expiresAt,
    })
    .from(connectorPermissionGrants)
    .where(activeMemberGrantCondition(owner, nowDate()));
  // whoami reports the same per-member view as the editor. Load routes in
  // one batch only when this inventory contains Workspace overrides.
  const slugs = new Set<string>();
  for (const { connectorSlug } of rules) {
    if (connectorSlug && workspaceServices.has(connectorSlug)) {
      slugs.add(connectorSlug);
    }
  }
  const routes = new Map<string, MemberRoute["kind"]>();
  if (slugs.size) {
    const plan = toolRouteSelection(owner, [...slugs]);
    const views = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .innerJoin(connectorCatalogEntries, plan.entry)
      .leftJoin(connectorToolRoutes, plan.route)
      .where(plan.where);
    for (const view of views) {
      routes.set(view.slug, memberRoute(view).kind);
    }
  }
  const permissionGrants = rules.flatMap((rule) => {
    if (rule.connectorSlug && slugs.has(rule.connectorSlug)) {
      const expected = rule.toolOrigin === null ? "http" : "tools";
      if (routes.get(rule.connectorSlug) !== expected) {
        return [];
      }
    }
    const target =
      rule.connectorSlug !== null
        ? {
            kind: "builtin" as const,
            connectorSlug: connectorSlugSchema.parse(rule.connectorSlug),
          }
        : rule.customConnectorId !== null
          ? {
              kind: "custom" as const,
              customConnectorId: rule.customConnectorId,
            }
          : null;
    if (!target) {
      throw new Error("Member connector permission has no target");
    }
    return ownedTargets.has(connectorAccountTargetKey(target))
      ? [
          {
            target,
            permission: rule.permission,
            action: rule.action,
            expiresAt: rule.expiresAt?.toISOString() ?? null,
          },
        ]
      : [];
  });
  return {
    chatThreadId: run.chatThreadId,
    permissionGrants,
    accounts: result.accounts.map((account) => {
      return {
        target: account.target,
        connectionId: account.connectionId,
        displayName: account.displayName,
        enabled: account.enabled,
        isCurrent:
          current.get(connectorAccountTargetKey(account.target)) ===
          account.connectionId,
        isDefault: account.isDefault,
      };
    }),
  };
});
const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const inventory = await get(inventory$);
  signal.throwIfAborted();
  if (!inventory) {
    return missing;
  }
  return { status: 200 as const, body: inventory };
});
const select$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const body = await get(bodyResultOf(runConnectorAccountsContract.select));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const run = await get(run$);
  signal.throwIfAborted();
  if (!run) {
    return missing;
  }
  const owner = {
    ...(await get(identity$)),
    chatThreadId: run.chatThreadId,
    target: body.data.target,
  };
  signal.throwIfAborted();
  if (
    !(await set(
      setChatConnectorCurrent$,
      owner,
      body.data.connectionId,
      signal,
    ))
  ) {
    return badRequestMessage(
      "Account is unavailable or not allowed in this Chat; request owner approval first",
    );
  }
  await publishChatThreadDetailChangedSafely(owner.userId, owner.chatThreadId);
  signal.throwIfAborted();
  return { status: 200 as const, body: body.data };
});
const runAuth = {
  accept: ["agent"],
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "connector-account:switch",
} as const;

const ownerAuth = {
  accept: ["session"],
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

// Surface: old web/app -> API. Retired thread-scoped approval routes kept as 404 stubs for frozen iOS 0.73.0 (252).
// Remove once a replacement iOS build is live and the iOS client floor excludes 0.73.0 (#50170, #56017).
const retiredApproval$ = command(() => {
  return missing;
});
export const runConnectorAccountRoutes: readonly RouteEntry[] = [
  {
    route: runConnectorAccountsContract.list,
    handler: authRoute(runAuth, list$),
  },
  {
    route: runConnectorAccountsContract.select,
    handler: authRoute(runAuth, select$),
  },
  {
    route: runConnectorAccountsContract.approve,
    handler: authRoute(ownerAuth, retiredApproval$),
  },
  {
    route: runConnectorAccountsContract.approveMember,
    handler: authRoute(ownerAuth, retiredApproval$),
  },
];
