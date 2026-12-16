import { command } from "ccstate";
import { and, eq, inArray, isNull, or, sql, type SQL } from "drizzle-orm";
import { artifacts } from "@okouai/db/schema/artifact";
import {
  artifactEmailInvitations,
  artifactShares,
} from "@okouai/db/schema/artifact-share";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import { db$, writeDb$ } from "../external/db";

interface ShareTarget {
  readonly artifactId: string;
  readonly orgId: string;
}

function shareScope(
  table: typeof artifactShares | typeof artifactEmailInvitations,
  targets: readonly ShareTarget[],
): SQL {
  const byOrg = new Map<string, string[]>();
  for (const { orgId, artifactId } of targets) {
    const ids = byOrg.get(orgId) ?? [];
    ids.push(artifactId);
    byOrg.set(orgId, ids);
  }
  return (
    or(
      ...[...byOrg].map(([orgId, ids]) => {
        return and(eq(table.orgId, orgId), inArray(table.artifactId, ids));
      }),
    ) ?? sql`false`
  );
}

/** Consume invitations and publish grants atomically; a revoked invitation cannot be claimed. */
const claimInvitations$ = command(
  async (
    { get, set },
    args: { readonly targets: readonly ShareTarget[]; readonly userId: string },
    signal: AbortSignal,
  ) => {
    const scope = shareScope(artifactEmailInvitations, args.targets);
    const [pending] = await get(db$)
      .select({ id: artifactEmailInvitations.id })
      .from(artifactEmailInvitations)
      .where(scope)
      .limit(1);
    signal.throwIfAborted();
    if (!pending) {
      return;
    }
    const user = await findClerkUser(get(clerk$), args.userId, signal);
    if (!user || user.banned) {
      return;
    }
    const emails = user.emailAddresses
      .filter((address) => {
        return address.verification?.status === "verified";
      })
      .map((address) => {
        return address.emailAddress.trim().toLowerCase();
      });
    if (emails.length === 0) {
      return;
    }
    await set(writeDb$).execute(sql`
      WITH claimed AS (
        DELETE FROM ${artifactEmailInvitations}
        USING ${artifacts}
        WHERE ${scope}
          AND ${inArray(artifactEmailInvitations.email, emails)}
          AND ${eq(artifacts.id, artifactEmailInvitations.artifactId)}
          AND ${eq(artifacts.orgId, artifactEmailInvitations.orgId)}
          AND ${isNull(artifacts.deletedAt)}
        RETURNING ${artifactEmailInvitations.artifactId}, ${artifactEmailInvitations.orgId},
          ${artifactEmailInvitations.email}, ${artifactEmailInvitations.role}
      ), recipient AS (
        SELECT artifact_id, org_id, min(email) AS email,
          CASE WHEN bool_or(role = 'editor') THEN 'editor' ELSE 'viewer' END AS role
        FROM claimed GROUP BY artifact_id, org_id
      )
      INSERT INTO ${artifactShares} (user_id, org_id, artifact_id, email, role)
      SELECT ${args.userId}, org_id, artifact_id, email, role FROM recipient
      ON CONFLICT (user_id, org_id, artifact_id) DO UPDATE
        SET role = CASE WHEN ${artifactShares.role} = 'editor' OR excluded.role = 'editor'
          THEN 'editor' ELSE 'viewer' END
    `);
    signal.throwIfAborted();
  },
);

export const claimArtifactEmailInvitations$ = command(
  (
    { set },
    args: ShareTarget & { readonly userId: string },
    signal: AbortSignal,
  ) => {
    return set(
      claimInvitations$,
      { targets: [args], userId: args.userId },
      signal,
    );
  },
);

export const readArtifactViewerGrants$ = command(
  async (
    { get, set },
    input: readonly ShareTarget[],
    userId: string,
    signal: AbortSignal,
  ) => {
    const targets = [
      ...new Map(
        input.map((target) => {
          return [target.artifactId, target];
        }),
      ).values(),
    ];
    if (!targets.length) {
      return new Set<string>();
    }
    await set(claimInvitations$, { targets, userId }, signal);
    const rows = await get(db$)
      .select({ id: artifactShares.artifactId })
      .from(artifactShares)
      .where(
        and(
          eq(artifactShares.userId, userId),
          shareScope(artifactShares, targets),
        ),
      );
    signal.throwIfAborted();
    return new Set(
      rows.map((row) => {
        return row.id;
      }),
    );
  },
);
