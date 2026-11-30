import { command } from "ccstate";
import type { ArtifactChannelRecipient } from "./artifact-channel-access.service";
import type { ChannelSharingResource } from "./artifact-channel-resource.service";
import { addArtifactShare$ } from "./artifact-access.service";
import { consumeHostedSiteSharingQuota$ } from "./hosted-site-sharing-quota.service";
import { settle } from "../utils";
import { logger } from "../../lib/log";
import { ArtifactStorageAuthorizationError } from "../external/s3";

const L = logger("ArtifactChannelGrants");

export const grantArtifactChannelMembers$ = command(
  async (
    { set },
    args: {
      readonly resource: ChannelSharingResource;
      readonly recipients: readonly ArtifactChannelRecipient[];
      readonly unresolved: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    const outboxIds: string[] = [];
    let processed = 0;
    let attempted = 0;
    let limited =
      args.recipients.length > 0 &&
      (await set(
        consumeHostedSiteSharingQuota$,
        {
          userId: args.resource.userId,
          orgId: args.resource.orgId,
          kind: "channel-share",
        },
        signal,
      )) !== null;
    const unresolved = [...args.unresolved];
    const reported = new Set<
      ArtifactStorageAuthorizationError["storageOperation"]
    >();
    for (const recipient of args.recipients) {
      if (limited) {
        break;
      }
      if (!recipient.recipient) {
        unresolved.push(recipient.memberId);
        continue;
      }
      const retryAfter = await set(
        consumeHostedSiteSharingQuota$,
        {
          userId: args.resource.userId,
          orgId: args.resource.orgId,
          kind: "channel-recipient",
          email: recipient.email,
        },
        signal,
      );
      if (retryAfter !== null) {
        limited = true;
        break;
      }
      attempted++;
      const shared = await settle(
        set(
          addArtifactShare$,
          {
            artifactId: args.resource.artifactId,
            userId: args.resource.userId,
            orgId: args.resource.orgId,
            recipient: recipient.recipient,
          },
          signal,
        ),
        signal,
      );
      if (!shared.ok || shared.value.status !== "ok") {
        if (
          !shared.ok &&
          shared.error instanceof ArtifactStorageAuthorizationError &&
          !reported.has(shared.error.storageOperation)
        ) {
          L.error("Storage denied a channel artifact grant", {
            error: shared.error,
          });
          reported.add(shared.error.storageOperation);
        }
        unresolved.push(recipient.memberId);
        continue;
      }
      processed++;
      outboxIds.push(shared.value.outboxId);
    }
    return {
      processed,
      unresolved,
      remaining: limited ? args.recipients.length - attempted : 0,
      outboxIds,
    };
  },
);
