import { command } from "ccstate";
import { and, eq, inArray, isNull, sql } from "drizzle-orm";
import { artifacts } from "@okouai/db/schema/artifact";
import {
  artifactEmailInvitations,
  artifactShares,
} from "@okouai/db/schema/artifact-share";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import { db$, writeDb$ } from "../external/db";

/** Consume invitations and publish grants atomically; a revoked invitation cannot be claimed. */
export const claimArtifactEmailInvitations$ = command(
  async (
    { get, set },
    args: {
      readonly artifactId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const [pending] = await get(db$)
      .select({ id: artifactEmailInvitations.id })
      .from(artifactEmailInvitations)
      .where(
        and(
          eq(artifactEmailInvitations.artifactId, args.artifactId),
          eq(artifactEmailInvitations.orgId, args.orgId),
        ),
      )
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
        WHERE ${eq(artifactEmailInvitations.artifactId, args.artifactId)}
          AND ${eq(artifactEmailInvitations.orgId, args.orgId)}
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
