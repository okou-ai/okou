import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import {
  array,
  literal,
  object,
  string,
  url as zUrl,
  enum as zEnum,
} from "zod";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import {
  signSlackArtifactShare,
  verifySlackArtifactShare,
  slackArtifactSharingBlocks,
  SLACK_ARTIFACT_SHARE_ACTIONS,
  type SlackArtifactShareState,
} from "../../lib/slack-artifact-sharing";
import {
  channelSharingNotice,
  type ChannelSharingResult,
} from "./artifact-channel-policy";
import { mapConcurrent } from "../../lib/map-concurrent";
import { db$ } from "../external/db";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import { slackArtifactPreviewBlocks } from "../../lib/slack-artifact-preview";
import {
  createSlackClient,
  unfurlSlackLinks,
} from "../external/slack-message-client";
import {
  artifactChannelMemberAccess$,
  type ChannelMemberAccess,
  type ArtifactChannelRecipient,
} from "./artifact-channel-access.service";
import {
  applyChannelSharingAction$,
  grantArtifactChannelMembers$,
} from "./artifact-channel-grants.service";
import { artifactChannelPreview$ } from "./artifact-channel-preview.service";
import { slackPreviewImageUrl } from "./slack-preview-image.service";
import { settle } from "../utils";
import { decryptPersistentSecretValue } from "./crypto.utils";
import {
  channelSharingResource$,
  channelSharingUrl$,
  resolveChannelSharingResource$,
  type ChannelSharingResource,
} from "./artifact-channel-resource.service";
import { consumeHostedSiteSharingQuota$ } from "./hosted-site-sharing-quota.service";

interface SlackActor {
  readonly workspaceId: string;
  readonly slackUserId: string;
}

const slackActor$ = command(
  async ({ get }, actor: SlackActor, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select({
        userId: slackOrgConnections.userId,
        orgId: slackOrgInstallations.orgId,
        botScopes: slackOrgInstallations.botScopes,
        encryptedBotToken: slackOrgInstallations.encryptedBotToken,
        installedByUserId: slackOrgInstallations.installedByUserId,
      })
      .from(slackOrgConnections)
      .innerJoin(
        slackOrgInstallations,
        eq(
          slackOrgInstallations.slackWorkspaceId,
          slackOrgConnections.slackWorkspaceId,
        ),
      )
      .where(
        and(
          eq(slackOrgConnections.slackWorkspaceId, actor.workspaceId),
          eq(slackOrgConnections.slackUserId, actor.slackUserId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row?.orgId || !row.botScopes) {
      return null;
    }
    const user = await findClerkUser(get(clerk$), row.userId, signal);
    if (!user || user.banned) {
      return null;
    }
    const scopes = array(string()).parse(JSON.parse(row.botScopes));
    if (
      ![
        "chat:write",
        "channels:read",
        "groups:read",
        "users:read",
        "users:read.email",
      ].every((scope) => {
        return scopes.includes(scope);
      })
    ) {
      return null;
    }
    const token = await decryptPersistentSecretValue(row.encryptedBotToken, {
      orgId: row.orgId,
      userId: row.installedByUserId ?? undefined,
    });
    signal.throwIfAborted();
    return {
      userId: row.userId,
      botToken: token,
      canUnfurl:
        scopes.includes("links:read") && scopes.includes("links:write"),
      client: createSlackClient(token, { automaticRetries: false }),
    };
  },
);

interface ChannelCoverage {
  readonly recipients: readonly ArtifactChannelRecipient[];
  readonly unresolved: readonly string[];
  readonly unconfirmed: number;
  readonly pendingInvitations: number;
  readonly complete: boolean;
  readonly senderIsMember: boolean;
}

/** Inspect access without claiming invitations or changing any grants. */
const channelCoverage$ = command(
  async (
    { get, set },
    args: SlackActor & {
      readonly channelId: string;
      readonly resource: ChannelSharingResource;
      readonly botToken: string;
    },
    signal: AbortSignal,
  ): Promise<ChannelCoverage> => {
    const client = createSlackClient(args.botToken, {
      automaticRetries: false,
    });
    const listed = await settle(
      client.fetchConversationMembers(args.channelId),
      signal,
    );
    if (!listed.ok || !listed.value.includes(args.slackUserId)) {
      return {
        recipients: [],
        unresolved: [],
        unconfirmed: 0,
        pendingInvitations: 0,
        complete: listed.ok,
        senderIsMember: false,
      };
    }
    const connections = await get(db$)
      .select({
        slackUserId: slackOrgConnections.slackUserId,
        userId: slackOrgConnections.userId,
      })
      .from(slackOrgConnections)
      .where(
        and(
          eq(slackOrgConnections.slackWorkspaceId, args.workspaceId),
          inArray(slackOrgConnections.slackUserId, [...listed.value]),
        ),
      );
    signal.throwIfAborted();
    const accounts = new Map(
      connections.map((connection) => {
        return [connection.slackUserId, connection.userId];
      }),
    );
    const members = listed.value.filter((id) => {
      return id !== args.slackUserId;
    });
    const access = await mapConcurrent(
      members,
      10,
      async (slackUserId): Promise<ChannelMemberAccess> => {
        const profile = await settle(
          client.fetchUserIdentity(slackUserId),
          signal,
        );
        if (!profile.ok || !profile.value) {
          return { kind: "unknown", memberId: slackUserId };
        }
        if (profile.value.deleted || profile.value.isBot) {
          return { kind: "covered" };
        }
        const result = await settle(
          set(
            artifactChannelMemberAccess$,
            {
              resource: args.resource,
              memberId: slackUserId,
              userId:
                profile.value.teamId === args.workspaceId
                  ? accounts.get(slackUserId)
                  : undefined,
              email: profile.value.email,
            },
            signal,
          ),
          signal,
        );
        return result.ok
          ? result.value
          : { kind: "unknown", memberId: slackUserId };
      },
    );
    signal.throwIfAborted();
    const recipients: ArtifactChannelRecipient[] = [];
    const unresolved: string[] = [];
    const seen = new Set<string>();
    let unconfirmed = 0;
    let pendingInvitations = 0;
    for (const member of access) {
      if (member.kind === "invited") {
        pendingInvitations++;
      }
      if (member.kind === "unknown") {
        unresolved.push(member.memberId);
      }
      if (member.kind !== "recipient" || seen.has(member.value.email)) {
        continue;
      }
      seen.add(member.value.email);
      recipients.push(member.value);
      if (!member.value.recipient) {
        unconfirmed++;
      }
    }
    return {
      recipients,
      unresolved,
      unconfirmed,
      pendingInvitations,
      complete: true,
      senderIsMember: true,
    };
  },
);

function everyoneCanView(coverage: ChannelCoverage): boolean {
  return (
    coverage.complete &&
    coverage.senderIsMember &&
    coverage.recipients.length === 0 &&
    coverage.unresolved.length === 0 &&
    coverage.pendingInvitations === 0
  );
}

const publishSlackChannelPreview$ = command(
  async (
    { set },
    args: {
      readonly resource: ChannelSharingResource;
      readonly botToken: string;
      readonly url: string;
      readonly channelId: string;
      readonly messageTs: string;
    },
    signal: AbortSignal,
  ) => {
    const preview = await set(artifactChannelPreview$, args.resource, signal);
    if (!preview) {
      return;
    }
    await unfurlSlackLinks(
      args.botToken,
      {
        channel: args.channelId,
        ts: args.messageTs,
        unfurls: {
          [args.url]: {
            blocks: slackArtifactPreviewBlocks(args.url, {
              ...preview,
              imageUrl: preview.imageUrl
                ? slackPreviewImageUrl(preview.imageUrl)
                : null,
            }),
          },
        },
      },
      signal,
    );
  },
);

/** Rechecks live grants after an action; an invitation alone never permits a shared preview. */
export const refreshSlackArtifactChannelPreview$ = command(
  async ({ set }, state: SlackArtifactShareState, signal: AbortSignal) => {
    const actor = await set(slackActor$, state, signal);
    if (!actor?.canUnfurl || actor.userId !== state.userId) {
      return;
    }
    const resource = await set(channelSharingResource$, state, signal);
    if (
      !resource ||
      resource.audience === "public" ||
      resource.orgId !== state.orgId
    ) {
      return;
    }
    const coverage = await set(
      channelCoverage$,
      { ...state, resource, botToken: actor.botToken },
      signal,
    );
    if (everyoneCanView(coverage)) {
      await set(
        publishSlackChannelPreview$,
        { ...state, resource, botToken: actor.botToken },
        signal,
      );
    }
  },
);

export const promptSlackArtifactChannelSharing$ = command(
  async (
    { set },
    args: SlackActor & {
      readonly channelId: string;
      readonly messageTs: string;
      readonly threadTs?: string;
      readonly urls: readonly string[];
    },
    signal: AbortSignal,
  ) => {
    const actor = await set(slackActor$, args, signal);
    if (!actor) {
      return;
    }
    const prompted = new Set<string>();
    for (const url of args.urls) {
      const resource = await set(
        resolveChannelSharingResource$,
        { url, userId: actor.userId },
        signal,
      );
      if (
        !resource ||
        resource.audience === "public" ||
        prompted.has(`${resource.kind}:${resource.id}`)
      ) {
        continue;
      }
      prompted.add(`${resource.kind}:${resource.id}`);
      const limited = await set(
        consumeHostedSiteSharingQuota$,
        { userId: resource.userId, orgId: resource.orgId, kind: "search" },
        signal,
      );
      if (limited !== null) {
        continue;
      }
      const coverage = await set(
        channelCoverage$,
        { ...args, resource, botToken: actor.botToken },
        signal,
      );
      if (everyoneCanView(coverage)) {
        if (actor.canUnfurl) {
          await set(
            publishSlackChannelPreview$,
            { ...args, url, resource, botToken: actor.botToken },
            signal,
          );
        }
        continue;
      }
      if (coverage.complete && !coverage.senderIsMember) {
        continue;
      }
      const token = signSlackArtifactShare({
        ...args,
        url,
        kind: resource.kind,
        id: resource.id,
        userId: resource.userId,
        orgId: resource.orgId,
      });
      const blocks = slackArtifactSharingBlocks({
        token,
        url: await set(channelSharingUrl$, resource, signal),
        title: resource.title,
        audience: resource.audience,
        missing: coverage.recipients.length - coverage.unconfirmed,
        unknown:
          coverage.unresolved.length +
          coverage.unconfirmed +
          coverage.pendingInvitations,
      });
      const result = await actor.client.postEphemeral({
        channel: args.channelId,
        user: args.slackUserId,
        text: "Some channel members may need access to your artifact.",
        threadTs: args.threadTs,
        blocks,
      });
      signal.throwIfAborted();
      if (result.kind !== "ok") {
        throw new Error(
          `Slack artifact sharing prompt failed: ${result.error}`,
        );
      }
    }
  },
);

const interactionSchema = object({
  type: literal("block_actions"),
  team: object({ id: string().min(1) }),
  user: object({ id: string().min(1) }),
  channel: object({ id: string().min(1) }),
  response_url: zUrl(),
  actions: array(
    object({
      action_id: zEnum(Object.values(SLACK_ARTIFACT_SHARE_ACTIONS)),
      value: string(),
    }),
  )
    .min(1)
    .max(1),
});

export function slackArtifactShareInteraction(payload: unknown) {
  const parsed = interactionSchema.safeParse(payload);
  if (!parsed.success) {
    return null;
  }
  const action = parsed.data.actions[0];
  if (!action) {
    return null;
  }
  const state = verifySlackArtifactShare(action.value);
  if (
    !state ||
    state.workspaceId !== parsed.data.team.id ||
    state.channelId !== parsed.data.channel.id
  ) {
    return { kind: "invalid" as const };
  }
  if (state.slackUserId !== parsed.data.user.id) {
    return { kind: "denied" as const };
  }
  const callback = new URL(parsed.data.response_url);
  if (
    callback.protocol !== "https:" ||
    !["hooks.slack.com", "hooks.slack-gov.com"].includes(callback.hostname) ||
    callback.port ||
    callback.username ||
    callback.password ||
    !callback.pathname.startsWith("/actions/")
  ) {
    return { kind: "invalid" as const };
  }
  return {
    kind: "action" as const,
    state,
    action: action.action_id,
    responseUrl: callback.href,
  };
}

export type SlackArtifactShareInteraction = Extract<
  NonNullable<ReturnType<typeof slackArtifactShareInteraction>>,
  { kind: "action" }
>;

export const applySlackArtifactChannelSharing$ = command(
  ({ set }, input: SlackArtifactShareInteraction, signal: AbortSignal) => {
    let botToken = "";
    const audience =
      input.action === SLACK_ARTIFACT_SHARE_ACTIONS.channel
        ? "channel"
        : input.action === SLACK_ARTIFACT_SHARE_ACTIONS.organization
          ? "organization"
          : "public";
    return set(
      applyChannelSharingAction$,
      {
        audience,
        refreshOnAlreadyShared: true,
        loadResource: async () => {
          const actor = await set(slackActor$, input.state, signal);
          const resource =
            actor?.userId === input.state.userId
              ? await set(channelSharingResource$, input.state, signal)
              : null;
          if (!actor || resource?.orgId !== input.state.orgId) {
            return null;
          }
          botToken = actor.botToken;
          return resource;
        },
        shareChannel: async (
          resource,
          quota,
        ): Promise<ChannelSharingResult | "conflict"> => {
          const coverage = await set(
            channelCoverage$,
            { ...input.state, resource, botToken },
            signal,
          );
          if (!coverage.complete || !coverage.senderIsMember) {
            return channelSharingNotice(
              "The current channel members could not be verified. No access changes were made.",
            );
          }
          if (everyoneCanView(coverage)) {
            return channelSharingNotice(
              "All current channel members already have access.",
              true,
            );
          }
          const shared = await set(
            grantArtifactChannelMembers$,
            {
              resource,
              recipients: coverage.recipients,
              unresolved: coverage.unresolved,
              quota,
            },
            signal,
          );
          if (shared.status === "conflict") {
            return "conflict";
          }
          const { processed, unresolved, remaining, invitations } = shared;
          const text = [
            `Access granted or invitations created for ${processed} current channel ${processed === 1 ? "member" : "members"}.`,
            ...(unresolved.length
              ? [
                  `Could not finish sharing with: ${unresolved
                    .map((id) => {
                      return `<@${id}>`;
                    })
                    .join(", ")}.`,
                ]
              : []),
            ...(remaining > 0
              ? [
                  `The sharing limit was reached with ${remaining} remaining. Share the link again later to finish those invitations.`,
                ]
              : []),
            ...(!processed && !unresolved.length && remaining === 0
              ? ["All current members already have access or an invitation."]
              : []),
            "Later channel joins and departures do not change these grants.",
          ].join("\n");
          return { text, invitations, refresh: true };
        },
      },
      signal,
    );
  },
);
