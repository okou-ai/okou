import { command } from "ccstate";
import type { ArtifactShareAccount } from "@okouai/api-contracts/contracts/artifact-access";
import type { ArtifactChannelRecipient } from "./artifact-channel-access.service";
import type { ChannelSharingResource } from "./artifact-channel-resource.service";
import { addArtifactShares$ } from "./artifact-access.service";
import { consumeHostedSiteSharingQuota$ } from "./hosted-site-sharing-quota.service";
import { settle } from "../utils";
import { sendEmailOutboxItem$ } from "./email-common.service";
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
    const admitted: {
      readonly memberId: string;
      readonly account: ArtifactShareAccount;
    }[] = [];
    let remaining = 0;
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

    for (const recipient of args.recipients) {
      if (limited) {
        remaining++;
        continue;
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
        remaining++;
        continue;
      }
      admitted.push({
        memberId: recipient.memberId,
        account: recipient.recipient,
      });
    }
    if (!admitted.length) {
      return {
        status: "ok" as const,
        processed: 0,
        unresolved,
        remaining,
        outboxIds: [],
      };
    }

    const shared = await settle(
      set(
        addArtifactShares$,
        {
          artifactId: args.resource.artifactId,
          orgId: args.resource.orgId,
          userId: args.resource.userId,
          expectedPolicy: args.resource,
          recipients: admitted.map(({ account }) => {
            return account;
          }),
        },
        signal,
      ),
      signal,
    );
    if (shared.ok && shared.value.status === "conflict") {
      return { status: "conflict" as const };
    }
    if (!shared.ok || shared.value.status !== "ok") {
      if (
        !shared.ok &&
        shared.error instanceof ArtifactStorageAuthorizationError
      ) {
        L.error("Storage denied a channel artifact grant", {
          error: shared.error,
        });
      }
      return {
        status: "ok" as const,
        processed: 0,
        unresolved: [
          ...unresolved,
          ...admitted.map(({ memberId }) => {
            return memberId;
          }),
        ],
        remaining,
        outboxIds: [],
      };
    }
    return {
      status: "ok" as const,
      processed: shared.value.outboxIds.length,
      unresolved,
      remaining,
      outboxIds: shared.value.outboxIds,
    };
  },
);

export const deliverChannelSharingInvitations$ = command(
  async ({ set }, outboxIds: readonly string[], signal: AbortSignal) => {
    for (const id of outboxIds) {
      await set(sendEmailOutboxItem$, id, signal);
    }
  },
);
