import { and, eq, sql } from "drizzle-orm";
import { artifacts } from "@okouai/db/schema/artifact";
import { artifactShares } from "@okouai/db/schema/artifact-share";
import type { OutboundEmail } from "./email-common.service";
import type { ChannelSharingResource } from "./artifact-channel-resource.service";

export type ChannelSharingPolicy = Pick<
  ChannelSharingResource,
  "artifactId" | "audience" | "shares"
>;

/** Recheck the observed audience and grants in the statement that writes access. */
export function matchesChannelSharingPolicy(policy: ChannelSharingPolicy) {
  const shares = Object.fromEntries(
    policy.shares.map(({ userId, email }) => {
      return [userId, email];
    }),
  );
  return and(
    eq(artifacts.id, policy.artifactId),
    eq(artifacts.visibility, policy.audience),
    sql`COALESCE((
      SELECT jsonb_object_agg(${artifactShares.userId}, ${artifactShares.email})
      FROM ${artifactShares}
      WHERE ${artifactShares.artifactId} = ${artifacts.id}
        AND ${artifactShares.orgId} = ${artifacts.orgId}
    ), '{}'::jsonb) = ${JSON.stringify(shares)}::jsonb`,
  );
}

export interface ChannelSharingResult {
  readonly text: string;
  readonly invitations: readonly OutboundEmail[];
  readonly refresh: boolean;
}

/** Per-click quota decisions. A null key represents the channel action itself. */
export type ChannelSharingQuota = Map<string | null, boolean>;

export function alreadySharedNotice(
  audience: ChannelSharingPolicy["audience"],
  shareWithWorkspace: boolean,
): string | undefined {
  if (audience === "public") {
    return "This artifact is already public. Anyone with the link can view it.";
  }
  if (audience === "organization" && shareWithWorkspace) {
    return "This artifact is already visible to its Okou workspace.";
  }
}

export function channelSharingNotice(
  text: string,
  refresh = false,
): ChannelSharingResult {
  return { text, invitations: [], refresh };
}

export async function runChannelSharingWithRetry(
  attempt: (
    quota: ChannelSharingQuota,
  ) => Promise<ChannelSharingResult | "conflict">,
): Promise<ChannelSharingResult> {
  const quota: ChannelSharingQuota = new Map();
  const result = await attempt(quota);
  if (result !== "conflict") {
    return result;
  }
  return sharingResultAfterRetry(await attempt(quota));
}

export function sharingResultAfterRetry(
  result: ChannelSharingResult | "conflict",
): ChannelSharingResult {
  return result === "conflict"
    ? channelSharingNotice(
        "Sharing settings changed again while this action was being applied. Share the link again to retry.",
      )
    : result;
}
