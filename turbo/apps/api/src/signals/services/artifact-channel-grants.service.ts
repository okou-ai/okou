import { command } from "ccstate";
import type { ArtifactShareAccount } from "@okouai/api-contracts/contracts/artifact-access";
import type { ArtifactChannelRecipient } from "./artifact-channel-access.service";
import {
  alreadySharedNotice,
  channelSharingNotice,
  runChannelSharingWithRetry,
  type ChannelSharingQuota,
  type ChannelSharingResult,
} from "./artifact-channel-policy";
import type { ChannelSharingResource } from "./artifact-channel-resource.service";
import {
  addArtifactShares$,
  updateArtifactVisibility$,
} from "./artifact-access.service";
import {
  consumeHostedSiteSharingQuota$,
  type SharingQuotaRequest,
} from "./hosted-site-sharing-quota.service";
import { settle } from "../utils";
import { sendEmail$, type OutboundEmail } from "./email-common.service";
import { logger } from "../../lib/log";
import { ArtifactStorageAuthorizationError } from "../external/s3";

const L = logger("ArtifactChannelGrants");

export const shareArtifactWithAudience$ = command(
  async (
    { set },
    resource: ChannelSharingResource,
    audience: "organization" | "public",
    signal: AbortSignal,
  ): Promise<ChannelSharingResult | "conflict"> => {
    const changed = await set(
      updateArtifactVisibility$,
      {
        artifactId: resource.artifactId,
        userId: resource.userId,
        orgId: resource.orgId,
        visibility: audience,
        expectedPolicy: resource,
      },
      signal,
    );
    if (changed.status === "conflict") {
      return "conflict";
    }
    const success = changed.status === "ok";
    return {
      text: success
        ? audience === "public"
          ? "This artifact is now public. Anyone with the link can view it."
          : "This artifact is now visible to its Okou workspace. People outside that workspace may still need invitations."
        : "Visibility could not be changed. Check the current settings and share the link again.",
      invitations: [],
      refresh: success,
    };
  },
);

const admitChannelShare$ = command(
  async (
    { set },
    args: {
      readonly resource: ChannelSharingResource;
      readonly quota: ChannelSharingQuota;
      readonly email: string | null;
    },
    signal: AbortSignal,
  ) => {
    const { resource, quota, email } = args;
    const previous = quota.get(email);
    if (previous !== undefined) {
      return previous;
    }
    const { userId, orgId } = resource;
    const request: SharingQuotaRequest =
      email === null
        ? { kind: "channel-share", userId, orgId }
        : { kind: "channel-recipient", userId, orgId, email };
    const retryAfter = await set(
      consumeHostedSiteSharingQuota$,
      request,
      signal,
    );
    const admitted = retryAfter === null;
    quota.set(email, admitted);
    return admitted;
  },
);

export const grantArtifactChannelMembers$ = command(
  async (
    { set },
    args: {
      readonly resource: ChannelSharingResource;
      readonly recipients: readonly ArtifactChannelRecipient[];
      readonly quota: ChannelSharingQuota;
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
      !(await set(
        admitChannelShare$,
        { resource: args.resource, quota: args.quota, email: null },
        signal,
      ));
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
      if (
        !(await set(
          admitChannelShare$,
          {
            resource: args.resource,
            quota: args.quota,
            email: recipient.email,
          },
          signal,
        ))
      ) {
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
        invitations: [],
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
        invitations: [],
      };
    }
    return {
      status: "ok" as const,
      processed: shared.value.grantedCount,
      unresolved,
      remaining,
      invitations: shared.value.invitations,
    };
  },
);

export const applyChannelSharingAction$ = command(
  (
    { set },
    args: {
      readonly audience: "channel" | "organization" | "public";
      readonly refreshOnAlreadyShared?: boolean;
      readonly loadResource: () => Promise<ChannelSharingResource | null>;
      readonly shareChannel: (
        resource: ChannelSharingResource,
        quota: ChannelSharingQuota,
      ) => Promise<ChannelSharingResult | "conflict">;
    },
    signal: AbortSignal,
  ): Promise<ChannelSharingResult> => {
    return runChannelSharingWithRetry(async (quota) => {
      const resource = await args.loadResource();
      if (!resource) {
        return channelSharingNotice(
          "You cannot change access to this link. This sharing action is no longer available.",
        );
      }
      const alreadyShared = alreadySharedNotice(
        resource.audience,
        args.audience === "organization",
      );
      if (alreadyShared) {
        return channelSharingNotice(
          alreadyShared,
          args.refreshOnAlreadyShared ?? false,
        );
      }
      if (args.audience !== "channel") {
        return set(shareArtifactWithAudience$, resource, args.audience, signal);
      }
      return args.shareChannel(resource, quota);
    });
  },
);

export const deliverChannelSharingInvitations$ = command(
  async (
    { set },
    invitations: readonly OutboundEmail[],
    signal: AbortSignal,
  ) => {
    for (const invitation of invitations) {
      await set(sendEmail$, invitation, signal);
    }
  },
);
