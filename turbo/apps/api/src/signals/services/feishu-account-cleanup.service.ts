import { command } from "ccstate";
import { and, eq, exists, isNull, or } from "drizzle-orm";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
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
    await db.delete(feishuOrgConnections).where(
      and(
        owner.kind === "organization"
          ? undefined
          : eq(feishuOrgConnections.userId, owner.userId),
        owner.kind === "user"
          ? undefined
          : or(
              eq(feishuOrgConnections.orgId, owner.orgId),
              and(
                isNull(feishuOrgConnections.orgId),
                exists(
                  db
                    .select({ id: feishuOrgInstallations.id })
                    .from(feishuOrgInstallations)
                    .where(
                      and(
                        eq(
                          feishuOrgInstallations.id,
                          feishuOrgConnections.installationId,
                        ),
                        eq(feishuOrgInstallations.orgId, owner.orgId),
                      ),
                    ),
                ),
              ),
            ),
      ),
    );
    signal.throwIfAborted();
  },
);
