import { command } from "ccstate";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { and, eq, exists, isNotNull, or, sql, type SQL } from "drizzle-orm";
import { literal, object } from "zod";

import { writeDb$ } from "../external/db";
import {
  type TeamsAccountOwner,
  teamsAccountOwnerCondition,
} from "./teams-workspace-identity.service";
import { isUniqueViolation, safeSqlStateCode } from "../../lib/pg-errors";
import { parseRawRows } from "../../lib/db-raw-rows";
import { builtinTokenConnectionPublicationClauses } from "./builtin-token-connection-publication";
import { connectorConnectionSelection } from "./connector-connection-write.service";
import { contextProjectionSchema } from "./context-rowset";
import {
  type PreparedBuiltinTokenPublication,
  committedBuiltinTokenConnection,
} from "./connector-data.service";
import { settle } from "../utils";

const teamsPublicationRow = object({
  connector: contextProjectionSchema(connectorConnectionSelection()).nullable(),
  complete: literal(1),
}).strict();

/** Both identities must commit together, even if an account changes during consent. */
function teamsPublicationSql(
  link: SQL,
  files: PreparedBuiltinTokenPublication,
) {
  const { metadata } = files.publication;
  const { resolution } = metadata;
  // A concurrent full Microsoft 365 grant must never be overwritten by a
  // file-only grant. Update the observed revision or insert a new account.
  const linked = exists(sql`(SELECT 1 FROM teams_link)`);
  const { clauses, complete } = builtinTokenConnectionPublicationClauses(
    {
      ...files.publication,
      metadata: {
        ...metadata,
        resolution:
          resolution.kind === "update"
            ? { ...resolution, insertIfMissing: null }
            : { ...resolution, matchExternalId: null },
      },
    },
    linked,
  );
  return sql`WITH teams_link AS (${link}), ${sql.join(clauses, sql`,\n`)}
    SELECT (SELECT payload FROM token_connection) AS connector,
      1 / CASE WHEN NOT (${linked}) OR (
        EXISTS (SELECT 1 FROM token_connection) AND (${complete})
      ) THEN 1 ELSE 0 END AS complete`;
}

/** Only call with the tenant and object ID verified by Microsoft OAuth. */
export const connectTeamsAccount$ = command(
  async (
    { set },
    args: TeamsAccountOwner & {
      readonly tenantId: string;
      readonly aadObjectId: string;
      readonly displayName: string | null;
      readonly principalName: string | null;
      readonly files?: PreparedBuiltinTokenPublication;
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
        const [row] = parseRawRows(
          teamsPublicationRow,
          await db.execute(teamsPublicationSql(link.getSQL(), files)),
        );
        if (!row) {
          throw new Error("Invalid Teams connection result");
        }
        return row.connector
          ? ({
              kind: "ok",
              files: committedBuiltinTokenConnection(
                row.connector,
                files.existing,
                files.cleanup,
              ),
            } as const)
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
            "idx_connectors_builtin_external_identity",
          ) ||
          isUniqueViolation(
            written.error,
            "idx_connectors_org_user_slug_default",
          ))
      ) {
        return {
          kind: "changed",
          message: "Microsoft 365 changed while connecting. Please try again.",
        } as const;
      }
      throw written.error;
    }
    return written.value ?? ({ kind: "forbidden", message } as const);
  },
);
