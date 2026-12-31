import { command, computed, type Computed } from "ccstate";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { teamsOrgInstallations } from "@okouai/db/schema/teams-org-installation";
import { connectors } from "@okouai/db/runtime/connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { and, eq, exists } from "drizzle-orm";

import { db$, writeDb$ } from "../external/db";
import { connectorMutation } from "./connector-mutation";

export interface TeamsAccountOwner {
  readonly orgId: string;
  readonly userId: string;
}

/** Account authority belongs to its persisted organization and user. */
export function teamsAccountOwnerCondition(identity: TeamsAccountOwner) {
  return and(
    eq(teamsOrgConnections.userId, identity.userId),
    eq(teamsOrgConnections.orgId, identity.orgId),
  );
}

export function teamsAccountConnection(
  identity$: Computed<TeamsAccountOwner | Promise<TeamsAccountOwner>>,
) {
  return computed(async (get) => {
    const identity = await get(identity$);
    const rows = await get(db$)
      .select({
        connection: teamsOrgConnections,
        installation: teamsOrgInstallations,
      })
      .from(teamsOrgConnections)
      .leftJoin(
        teamsOrgInstallations,
        eq(
          teamsOrgInstallations.teamsTenantId,
          teamsOrgConnections.teamsTenantId,
        ),
      )
      .where(teamsAccountOwnerCondition(identity))
      .limit(2);
    return rows.length === 1 ? rows[0] : undefined;
  });
}

/** Account-owned connections survive installation removal. */
export const removeTeamsInstallation$ = command(
  async ({ set }, tenantId: string, signal: AbortSignal) => {
    await set(writeDb$)
      .delete(teamsOrgInstallations)
      .where(eq(teamsOrgInstallations.teamsTenantId, tenantId));
    signal.throwIfAborted();
  },
);

/** Revoke identity authority on owner departure without deleting chat content. */
export const deleteTeamsOwnerAccounts$ = command(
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
    const removed = db.$with("removed_teams_members").as(
      db
        .delete(teamsOrgConnections)
        .where(
          owner.kind === "user"
            ? eq(teamsOrgConnections.userId, owner.userId)
            : and(
                owner.kind === "owner"
                  ? eq(teamsOrgConnections.userId, owner.userId)
                  : undefined,
                eq(teamsOrgConnections.orgId, owner.orgId),
              ),
        )
        .returning({
          orgId: teamsOrgConnections.orgId,
          userId: teamsOrgConnections.userId,
        }),
    );
    // Credential rows cascade from the member account. Keep the organization definition.
    const files = db.$with("removed_teams_files").as(
      db
        .delete(connectors)
        .where(
          exists(
            db
              .select({ id: orgCustomConnectorOauthConfigs.connectorId })
              .from(removed)
              .innerJoin(
                orgCustomConnectorOauthConfigs,
                eq(orgCustomConnectorOauthConfigs.orgId, removed.orgId),
              )
              .where(
                and(
                  eq(orgCustomConnectorOauthConfigs.providerAdapter, "teams"),
                  eq(connectors.orgId, removed.orgId),
                  eq(connectors.userId, removed.userId),
                  eq(
                    connectors.customConnectorId,
                    orgCustomConnectorOauthConfigs.connectorId,
                  ),
                ),
              ),
          ),
        )
        .returning({
          streamSeq: connectorMutation(true).as("stream_seq"),
          customConnectorId: connectors.customConnectorId,
          orgId: connectors.orgId,
          userId: connectors.userId,
        }),
    );
    const [account] = await db
      .with(removed, files)
      .select({
        userId: removed.userId,
        customConnectorId: files.customConnectorId,
      })
      .from(removed)
      .leftJoin(
        files,
        and(eq(removed.orgId, files.orgId), eq(removed.userId, files.userId)),
      )
      .limit(1);
    signal.throwIfAborted();
    return account;
  },
);
