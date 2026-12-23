import {
  connectorAccountTargetKey,
  type ConnectorAccountSelection,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectors } from "@okouai/db/runtime/connector";
import { chatThreadConnectorSelections } from "@okouai/db/schema/chat-thread-connector-selection";
import { and, asc, eq, or, sql } from "drizzle-orm";
import { QueryBuilder, type SelectedFieldsFlat } from "drizzle-orm/pg-core";
import {
  connectorAccountTargetCondition,
  connectorAccountTargetFromRow,
} from "./connector-account-resolution.service";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";

export type ChatConnectorExecutionOwner = {
  readonly orgId: string;
  readonly userId: string;
} & (
  | { readonly kind: "run"; readonly runId: string }
  | { readonly kind: "chat"; readonly chatThreadId: string }
);

type ExecutionTargets = string | readonly ConnectorAccountTarget[];

/** Account metadata, live eligibility, and selection for an owned Chat or Run. */
export function chatConnectorExecutionReadPlan(
  owner: ChatConnectorExecutionOwner,
  targets?: ExecutionTargets,
) {
  return chatConnectorExecutionWithFields(owner, targets, {});
}

export function chatMailboxExecutionReadPlan(
  owner: ChatConnectorExecutionOwner,
) {
  return chatConnectorExecutionWithFields(
    owner,
    [
      { kind: "builtin", connectorSlug: "gmail" },
      { kind: "builtin", connectorSlug: "outlook-mail" },
    ],
    {
      emailAddress: connectors.externalEmail,
      needsReconnect: connectors.needsReconnect,
    },
  );
}

function chatConnectorExecutionWithFields<Extra extends SelectedFieldsFlat>(
  owner: ChatConnectorExecutionOwner,
  targets: ExecutionTargets | undefined,
  extra: Extra,
) {
  return new QueryBuilder()
    .select({
      ...extra,
      chatThreadId: sql`${chatThreads.id}`
        .mapWith(chatThreads.id)
        .as("chat_thread_id"),
      connectionId: sql`${connectors.id}`
        .mapWith(connectors.id)
        .as("connection_id"),
      connectorSlug: connectors.connectorSlug,
      customConnectorId: connectors.customConnectorId,
      displayName: connectors.displayName,
      isDefault: connectors.isDefault,
      enabled: memberConnectorAccountAllowedSql().as("enabled"),
      selectedConnectionId: chatThreadConnectorSelections.connectorId,
    })
    .from(chatThreads)

    .leftJoin(
      activeAgentRuns,
      owner.kind === "run"
        ? and(
            eq(activeAgentRuns.runId, owner.runId),
            eq(activeAgentRuns.chatThreadId, chatThreads.id),
            eq(activeAgentRuns.orgId, owner.orgId),
            eq(activeAgentRuns.userId, owner.userId),
            eq(activeAgentRuns.status, "running"),
          )
        : sql`false`,
    )
    .innerJoin(
      connectors,
      and(
        eq(connectors.orgId, owner.orgId),
        eq(connectors.userId, owner.userId),
        targets === undefined
          ? undefined
          : typeof targets === "string"
            ? eq(connectors.connectorSlug, targets)
            : connectorAccountTargetCondition(targets),
      ),
    )
    .leftJoin(
      chatThreadConnectorSelections,
      and(
        eq(chatThreadConnectorSelections.chatThreadId, chatThreads.id),
        or(
          eq(
            chatThreadConnectorSelections.connectorSlug,
            connectors.connectorSlug,
          ),
          eq(
            chatThreadConnectorSelections.customConnectorId,
            connectors.customConnectorId,
          ),
        ),
      ),
    )
    .where(
      and(
        eq(chatThreads.userId, owner.userId),
        eq(chatThreads.orgId, owner.orgId),
        owner.kind === "run"
          ? eq(activeAgentRuns.runId, owner.runId)
          : eq(chatThreads.id, owner.chatThreadId),
      ),
    )
    .orderBy(asc(connectors.createdAt), asc(connectors.id));
}

export function chatConnectorExecutionFromRows(
  rows: readonly {
    readonly chatThreadId: string;
    readonly connectionId: string;
    readonly connectorSlug: string | null;
    readonly customConnectorId: string | null;
    readonly displayName: string | null;
    readonly isDefault: boolean;
    readonly enabled: boolean;
    readonly selectedConnectionId: string | null;
  }[],
) {
  const accounts = rows.flatMap((row) => {
    const target = connectorAccountTargetFromRow(row);
    if (
      target.kind === "builtin" &&
      !connectorSlugSchema.safeParse(target.connectorSlug).success
    ) {
      return [];
    }
    return [{ ...row, target }];
  });
  const current = new Map<string, (typeof accounts)[number]>();
  for (const account of accounts) {
    if (!account.enabled) {
      continue;
    }
    const key = connectorAccountTargetKey(account.target);
    const selected = current.get(key);
    if (
      !selected ||
      account.connectionId === account.selectedConnectionId ||
      (selected.connectionId !== selected.selectedConnectionId &&
        account.isDefault)
    ) {
      current.set(key, account);
    }
  }
  const selections: ConnectorAccountSelection[] = [...current.values()].map(
    ({ target, connectionId }) => {
      return { target, connectionId };
    },
  );
  return { accounts, selections };
}
