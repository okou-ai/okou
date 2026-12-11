import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { writeDb$ } from "../external/db";

/** Revoke account routing on departure; the source installation has another owner. */
export const deleteFeishuOwnerAccounts$ = command(
  async (
    { set },
    owner:
      | {
          readonly kind: "owner";
          readonly orgId: string;
          readonly userId: string;
        }
      | { readonly kind: "organization"; readonly orgId: string }
      | { readonly kind: "user"; readonly userId: string },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    await db
      .delete(feishuOrgConnections)
      .where(
        and(
          owner.kind === "organization"
            ? undefined
            : eq(feishuOrgConnections.userId, owner.userId),
          owner.kind === "user"
            ? undefined
            : eq(feishuOrgConnections.orgId, owner.orgId),
        ),
      );
    signal.throwIfAborted();
  },
);
