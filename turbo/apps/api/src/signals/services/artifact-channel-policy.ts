import { createHash } from "node:crypto";
import { and, eq, sql } from "drizzle-orm";
import { artifacts } from "@okouai/db/schema/artifact";
import { artifactShares } from "@okouai/db/schema/artifact-share";
import type { ChannelSharingResource } from "./artifact-channel-resource.service";

export type ChannelSharingPolicy = Pick<
  ChannelSharingResource,
  "artifactId" | "audience" | "shares"
>;

function shareEntries(policy: ChannelSharingPolicy) {
  return policy.shares.map(({ userId, email }) => {
    return [userId, email] as const;
  });
}

/** Bind the card to effective access, independently of grant row order or unrelated edits. */
export function channelSharingRevision(policy: ChannelSharingPolicy): string {
  const entries = shareEntries(policy).sort(([a], [b]) => {
    return a < b ? -1 : a > b ? 1 : 0;
  });
  return createHash("sha256")
    .update(JSON.stringify([policy.artifactId, policy.audience, entries]))
    .digest("base64url");
}

/** Recheck the observed audience and grants in the statement that writes access. */
export function matchesChannelSharingPolicy(policy: ChannelSharingPolicy) {
  return and(
    eq(artifacts.id, policy.artifactId),
    eq(artifacts.visibility, policy.audience),
    sql`COALESCE((
      SELECT jsonb_object_agg(${artifactShares.userId}, ${artifactShares.email})
      FROM ${artifactShares}
      WHERE ${artifactShares.artifactId} = ${artifacts.id}
        AND ${artifactShares.orgId} = ${artifacts.orgId}
    ), '{}'::jsonb) = ${JSON.stringify(Object.fromEntries(shareEntries(policy)))}::jsonb`,
  );
}

export function refreshedSharingNotice(
  policy: ChannelSharingPolicy,
  previousRevision: string | undefined,
): string {
  const notice = previousRevision
    ? "Sharing settings have already been updated."
    : "This older sharing card has expired. Its settings have been refreshed.";
  const audience = {
    public:
      "This artifact is already public. Anyone with the link can view it.",
    organization: "This artifact is visible to its Okou workspace.",
    private: "General access is private.",
  }[policy.audience];
  return `${notice} ${audience}`;
}
