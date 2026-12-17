import { workspaceMcpOnly } from "./google-workspace-access";
import { db$ } from "../external/db";
import { readConnectorRuntimeAuthSelection$ } from "./connector-catalog-slug-source.service";
import { loadEmailSourceMessageContext$ } from "./email-source-message.service";
import { readActiveNetworkPolicyRefreshes$ } from "./connector-network-policy-refresh.service";
import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import { agentRunConnectorDiagnosticRegistrationPayloadSchema } from "@okouai/api-contracts/contracts/runners";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";

import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRunConnectorDiagnosticRegistrations } from "@okouai/db/schema/agent-run-connector-diagnostic-registration";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { nowDate } from "../../lib/time";
import {
  chatConnectorExecutionFromRows,
  chatConnectorExecutionReadPlan,
} from "./chat-connector-execution";
import {
  buildEmailPrompt,
  type EmailMailboxConnection,
  type EmailPromptContext,
} from "./email-prompt";
import { resolveIntegrationNotePrompt } from "./integration-note-prompt.service";
import {
  activeMemberConnectorPermissionCondition,
  memberConnectorPermissionColumns,
} from "./member-connector-selection";

interface ActiveEmailScope {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly chatThreadId: string;
  readonly featureSwitchContext: FeatureSwitchContext;
}

/** Caller-owned reads honor cancellation before any mailbox credentials load. */
const readActiveEmailMailboxes$ = command(
  async ({ get }, args: ActiveEmailScope, signal: AbortSignal) => {
    const db = get(db$);
    const [run] = await db
      .select({
        payload: agentRunConnectorDiagnosticRegistrations.payload,
      })
      .from(activeAgentRuns)
      .innerJoin(
        agentRunConnectorDiagnosticRegistrations,
        eq(
          agentRunConnectorDiagnosticRegistrations.runId,
          activeAgentRuns.runId,
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.userId, args.userId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.chatThreadId, args.chatThreadId),
          eq(activeAgentRuns.status, "running"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run) {
      return null;
    }
    const targets = agentRunConnectorDiagnosticRegistrationPayloadSchema
      .parse(run.payload)
      .targets.flatMap<
        Pick<EmailMailboxConnection, "connectorSlug" | "connectionId">
      >((target) => {
        return target.kind === "builtin" &&
          (target.connectorSlug === "gmail" ||
            target.connectorSlug === "outlook-mail") &&
          target.sourceId
          ? [
              {
                connectorSlug: target.connectorSlug,
                connectionId: target.sourceId,
              },
            ]
          : [];
      });
    if (targets.length === 0) {
      return null;
    }

    const selections = chatConnectorExecutionFromRows(
      await db
        .select()
        .from(
          chatConnectorExecutionReadPlan({ ...args, kind: "run" }).as(
            "email_execution_accounts",
          ),
        ),
    ).selections;
    signal.throwIfAborted();
    const bindings = new Map(
      selections.flatMap((selection) => {
        const mailbox = targets.find((target) => {
          return (
            selection.target.kind === "builtin" &&
            target.connectorSlug === selection.target.connectorSlug
          );
        });
        return mailbox
          ? [
              [
                selection.connectionId,
                { ...mailbox, connectionId: selection.connectionId },
              ] as const,
            ]
          : [];
      }),
    );
    if (bindings.size === 0) {
      return null;
    }
    const rows = await db
      .select({
        connectionId: connectors.id,
        emailAddress: connectors.externalEmail,
        displayName: connectors.displayName,
      })
      .from(connectors)
      .where(
        and(
          inArray(connectors.id, [...bindings.keys()]),
          eq(connectors.userId, args.userId),
          eq(connectors.orgId, args.orgId),
          eq(connectors.needsReconnect, false),
        ),
      );
    signal.throwIfAborted();
    const mailboxes = rows.flatMap((row) => {
      const binding = bindings.get(row.connectionId);
      return binding ? [{ ...binding, ...row }] : [];
    });
    if (mailboxes.length === 0) {
      return null;
    }
    const memberRules = await db
      .select(memberConnectorPermissionColumns())
      .from(connectorPermissionGrants)
      .where(activeMemberConnectorPermissionCondition(args, nowDate()));
    signal.throwIfAborted();
    return { memberRules, mailboxes };
  },
);

/** Reuse the running Run's registered targets and current account/permissions. */
export const loadActiveEmailIntegrationContext$ = command(
  async (
    { set },
    args: ActiveEmailScope & {
      readonly email: EmailPromptContext & {
        readonly messageText: string;
      };
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const selection = await set(readActiveEmailMailboxes$, args, signal);
    const mcpOnly = workspaceMcpOnly(args.featureSwitchContext);
    const backgroundMailboxes =
      selection?.mailboxes.filter((mailbox) => {
        return !mcpOnly || mailbox.connectorSlug !== "gmail";
      }) ?? [];
    let messageContext = "";
    if (selection && backgroundMailboxes.length > 0) {
      const connectorSlugs = backgroundMailboxes.map((mailbox) => {
        return mailbox.connectorSlug;
      });
      const snapshot = await set(
        readConnectorRuntimeAuthSelection$,
        {
          connectorSlugs,
          firewallConnectorSlugs: connectorSlugs,
        },
        signal,
      );
      const refreshes = await set(readActiveNetworkPolicyRefreshes$, {
        connectorSlugs,
        snapshot,
        memberRules: selection.memberRules,
      });
      signal.throwIfAborted();
      messageContext = await set(
        loadEmailSourceMessageContext$,
        {
          ...args,
          mailboxes: backgroundMailboxes,
          snapshot,
          networkPolicies: Object.fromEntries(
            refreshes.map((refresh) => {
              return [refresh.connectorSlug, refresh.networkPolicy];
            }),
          ),
        },
        signal,
      );
    }
    const mailboxes = selection?.mailboxes ?? [];
    return buildEmailPrompt(
      args.email,
      resolveIntegrationNotePrompt({
        triggerSource: "email",
        featureSwitchContext: args.featureSwitchContext,
      }),
      mailboxes,
      messageContext,
      { includeHeaders: true, mcpOnly },
    );
  },
);
