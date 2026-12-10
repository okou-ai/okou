import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";

import { notFound } from "../../lib/error";
import { db$ } from "../external/db";
import { createSlackClient } from "../external/slack-message-client";
import { decryptPersistentSecretValue } from "./crypto.utils";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { resolveSlackRunSource$ } from "./slack-run-source.service";
import {
  authorizeSlackChannel$,
  resolveSlackTargetChannel$,
} from "./slack-message-context.service";

interface SlackWriteTarget {
  readonly userId: string;
  readonly orgId: string;
  readonly runId?: string;
  readonly channel?: string;
  readonly user?: string;
  readonly threadTs?: string;
  /** A persisted upload destination pins its installation across retries. */
  readonly workspaceId?: string;
  readonly allowSource?: boolean;
}

/** Choose an organization's bot or the current Run's exact input channel. */
export const resolveSlackWriteTarget$ = command(
  async ({ get, set }, args: SlackWriteTarget, signal: AbortSignal) => {
    const features = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    const source =
      args.allowSource !== false && args.runId && args.channel && !args.user
        ? await set(
            resolveSlackRunSource$,
            { ...args, runId: args.runId, channel: args.channel },
            signal,
          )
        : undefined;
    if (source && "status" in source) {
      return source;
    }
    const [organizationInstallation] = source
      ? []
      : await get(db$)
          .select()
          .from(slackOrgInstallations)
          .where(eq(slackOrgInstallations.orgId, args.orgId))
          .limit(1);
    signal.throwIfAborted();
    const installation = source?.installation ?? organizationInstallation;
    if (
      !installation ||
      (args.workspaceId && args.workspaceId !== installation.slackWorkspaceId)
    ) {
      return notFound(
        "No Slack installation found for this authorized destination",
      );
    }
    const botToken = source
      ? source.botToken
      : await decryptPersistentSecretValue(
          installation.encryptedBotToken,
          features,
        );
    signal.throwIfAborted();
    const client =
      source?.client ??
      createSlackClient(botToken, { automaticRetries: false });
    const target =
      source && args.channel
        ? await set(
            authorizeSlackChannel$,
            {
              botToken,
              connectedUser: source.slackUserId,
              channelId: args.channel,
              threadTs: args.threadTs,
              sourceBotUserId: source.installation.botUserId,
              ...(args.channel.startsWith("D")
                ? { recipientId: source.slackUserId }
                : {}),
            },
            signal,
          )
        : await set(
            resolveSlackTargetChannel$,
            {
              ...args,
              client,
              botToken,
              workspaceId: installation.slackWorkspaceId,
            },
            signal,
          );
    if ("status" in target) {
      return target;
    }
    return {
      ...target,
      client,
      workspaceId: installation.slackWorkspaceId,
    };
  },
);
