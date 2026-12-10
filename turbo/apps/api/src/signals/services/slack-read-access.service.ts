import { command, computed } from "ccstate";
import { organizationAuthContext$ } from "../auth/auth-context";
import { isSlackConversationSharedByMembers } from "../../lib/slack-client";
import { notFound } from "../../lib/error";
import { slackUserInstallation } from "./slack-data.service";
import { resolveSlackRunSource$ } from "./slack-run-source.service";

const identity$ = computed((get) => {
  return get(organizationAuthContext$);
});
const organizationInstallation$ = slackUserInstallation(identity$);

/** Shared credentials authorize the consumed source, not a workspace-wide read. */
export const resolveSlackReadInstallation$ = command(
  async (
    { get, set },
    args: { readonly channel?: string },
    signal: AbortSignal,
  ) => {
    const identity = get(identity$);
    const source = await set(
      resolveSlackRunSource$,
      { ...identity, channel: args.channel, foreignOnly: true },
      signal,
    );
    if (!source) {
      return { ...(await get(organizationInstallation$)), source: undefined };
    }
    if ("status" in source) {
      return source;
    }
    const shared = await isSlackConversationSharedByMembers(
      {
        token: source.botToken,
        slackUserId: source.slackUserId,
        botUserId: source.installation.botUserId,
        channelId: source.channelId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!shared) {
      return notFound(
        "This Slack conversation does not exist or is not shared by your connected Slack account and Okou.",
      );
    }
    return {
      kind: "connected" as const,
      workspaceId: source.installation.slackWorkspaceId,
      workspaceName: source.installation.slackWorkspaceName,
      botToken: source.botToken,
      slackUserId: source.slackUserId,
      source: {
        channelId: source.channelId,
        botUserId: source.installation.botUserId,
      },
    };
  },
);
