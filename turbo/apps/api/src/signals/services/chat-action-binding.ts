import { command, state } from "ccstate";
import { and, eq, gt, isNull, sql } from "drizzle-orm";
import { uuid } from "zod";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";

export const connectionActionId$ = state<string | undefined>(undefined);
type ActionOwner = Pick<typeof actions.$inferSelect, "orgId" | "userId">;
type ConnectionTarget = ActionOwner & {
  readonly connectorSlug?: string | null;
  readonly customConnectorId?: string | null;
  readonly accountMutation: ConnectorAccountMutationIntent;
};

// The page can nominate only its action ID. Scope, account and attempt are
// independently authenticated by the existing connector start command.
export const bindConnectionAction$ = command(
  async (
    { get, set },
    target: ConnectionTarget,
    attemptId: string,
    signal: AbortSignal,
  ) => {
    const id = uuid().safeParse(get(connectionActionId$)).data;
    if (!id) {
      return;
    }
    const account = target.accountMutation;
    const requestedId =
      account.intent === "reconnect" ? account.connectionId : null;
    const selector = target.customConnectorId
      ? sql`(arguments->>'connectorSlug'=${"custom:" + target.customConnectorId} OR EXISTS (
   SELECT 1 FROM ${orgCustomConnectors} c WHERE c.id=${target.customConnectorId} AND c.org_id=${target.orgId} AND c.slug=arguments->>'connectorSlug'))`
      : sql`arguments->>'connectorSlug'=${target.connectorSlug ?? null}`;
    const [bound] = await set(writeDb$)
      .update(actions)
      .set({ providerAttemptId: attemptId })
      .where(
        and(
          eq(actions.id, id),
          eq(actions.orgId, target.orgId),
          eq(actions.userId, target.userId),
          eq(actions.actionType, "connector.connect"),
          eq(actions.schemaVersion, 1),
          isNull(actions.outcome),
          gt(actions.expiresAt, nowDate()),
          selector,
          sql`(arguments->>'connectionId') IS NOT DISTINCT FROM ${requestedId}::text`,
        ),
      )
      .returning({ id: actions.id });
    signal.throwIfAborted();
    return bound?.id;
  },
);
