import { command } from "ccstate";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { and, eq, isNotNull, or } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import {
  type TeamsAccountOwner,
  teamsAccountOwnerCondition,
} from "./teams-workspace-identity.service";
import { isUniqueViolation, safeSqlStateCode } from "../../lib/pg-errors";
import {
  type CustomConnectorOAuthTokenResult,
  storeCustomConnectorOAuth2Connection$,
} from "./custom-connector-oauth2.service";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { settle } from "../utils";

/** Only call with the tenant and object ID verified by Microsoft OAuth. */
export const connectTeamsAccount$ = command(
  async (
    { set },
    args: TeamsAccountOwner & {
      readonly tenantId: string;
      readonly aadObjectId: string;
      readonly displayName: string | null;
      readonly principalName: string | null;
      readonly files?: {
        readonly featureContext: FeatureSwitchContext;
        readonly connectorId: string;
        readonly storageVersion: number;
        readonly definitionUpdatedAt: Date;
        readonly token: CustomConnectorOAuthTokenResult;
      };
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const current = await db
      .select()
      .from(teamsOrgConnections)
      .where(
        or(
          and(
            eq(teamsOrgConnections.teamsTenantId, args.tenantId),
            eq(teamsOrgConnections.teamsAadObjectId, args.aadObjectId),
          ),
          teamsAccountOwnerCondition(args),
        ),
      );
    signal.throwIfAborted();
    const message =
      "Disconnect your current Teams account before connecting another identity or organization.";
    if (
      current.some((row) => {
        return (
          row.userId !== args.userId ||
          row.orgId !== args.orgId ||
          row.teamsTenantId !== args.tenantId ||
          row.teamsAadObjectId !== args.aadObjectId
        );
      })
    ) {
      return { kind: "forbidden", message } as const;
    }
    const link = db
      .insert(teamsOrgConnections)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        teamsTenantId: args.tenantId,
        teamsAadObjectId: args.aadObjectId,
        teamsUserDisplayName: args.displayName,
        teamsUserPrincipalName: args.principalName,
      })
      .onConflictDoUpdate({
        target: [
          teamsOrgConnections.teamsAadObjectId,
          teamsOrgConnections.teamsTenantId,
        ],
        targetWhere: isNotNull(teamsOrgConnections.teamsAadObjectId),
        set: {
          orgId: args.orgId,
          teamsUserDisplayName: args.displayName,
          teamsUserPrincipalName: args.principalName,
        },
        setWhere: teamsAccountOwnerCondition(args),
      })
      .returning({ id: teamsOrgConnections.id });
    const written = await settle(
      (async () => {
        const { files } = args;
        if (!files) {
          const [connection] = await link;
          return connection ? ({ kind: "ok", files: null } as const) : null;
        }
        const result = await set(
          storeCustomConnectorOAuth2Connection$,
          {
            ...files,
            orgId: args.orgId,
            userId: args.userId,
            account: { intent: "add" },
            teamsLink: link.getSQL(),
          },
          signal,
        );
        return result.kind === "stored"
          ? { kind: "ok" as const, files: result }
          : null;
      })(),
      signal,
    );
    if (!written.ok) {
      if (isUniqueViolation(written.error, "idx_teams_org_connections_owner")) {
        return { kind: "forbidden", message } as const;
      }
      if (
        args.files &&
        (safeSqlStateCode(written.error) === "22012" ||
          isUniqueViolation(
            written.error,
            "idx_connectors_custom_external_identity",
          ) ||
          isUniqueViolation(
            written.error,
            "idx_connectors_org_user_custom_connector_default",
          ))
      ) {
        return {
          kind: "changed",
          message:
            "Teams file access changed while connecting. Please try again.",
        } as const;
      }
      throw written.error;
    }
    return written.value ?? ({ kind: "forbidden", message } as const);
  },
);
