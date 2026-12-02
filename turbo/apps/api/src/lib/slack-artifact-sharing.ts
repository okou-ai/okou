import { escapeText } from "entities/escape";
import { object, string, uuid, url as zUrl, enum as zEnum } from "zod";
import type { SlackKnownBlock } from "../signals/external/slack-block-kit";
import { channelSharingCardTokens } from "./channel-sharing-card-token";

export const SLACK_ARTIFACT_SHARE_ACTIONS = {
  channel: "artifact_share_channel",
  organization: "artifact_share_organization",
  public: "artifact_share_public",
} as const;

const stateSchema = object({
  workspaceId: string().min(1),
  slackUserId: string().min(1),
  channelId: string().min(1),
  messageTs: string().min(1),
  url: zUrl(),
  kind: zEnum(["file", "site"]),
  id: uuid(),
  userId: string().min(1),
  orgId: string().min(1),
});

export type SlackArtifactShareState = ReturnType<typeof stateSchema.parse>;

export const {
  sign: signSlackArtifactShare,
  verify: verifySlackArtifactShare,
} = channelSharingCardTokens("slack-artifact-sharing-v1", stateSchema);

export function slackArtifactSharingBlocks(args: {
  readonly token: string;
  readonly url: string;
  readonly title: string;
  readonly audience: "private" | "organization";
  readonly notice?: string;
  readonly missing: number;
  readonly unknown: number;
}): SlackKnownBlock[] {
  const text = [
    ...(args.notice ? [args.notice] : []),
    ...(args.missing > 0
      ? [
          `${args.missing} channel ${args.missing === 1 ? "member needs" : "members need"} access to this artifact.`,
        ]
      : []),
    ...(args.unknown > 0
      ? [
          `Access could not be confirmed for ${args.unknown} ${args.unknown === 1 ? "member" : "members"}.`,
        ]
      : []),
    ...(args.missing === 0 && args.unknown === 0
      ? ["Channel access could not be checked."]
      : []),
  ].join("\n");
  return [
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text: `*<${escapeText(args.url.replaceAll("|", "%7C"))}|${escapeText(args.title).replaceAll("&nbsp;", "\u00a0").replaceAll("|", "¦")}>*\n${text}`,
        verbatim: true,
      },
    },
    {
      type: "actions",
      elements: [
        {
          type: "button",
          text: {
            type: "plain_text",
            text: "Share with current channel members",
          },
          style: "primary",
          action_id: SLACK_ARTIFACT_SHARE_ACTIONS.channel,
          value: args.token,
        },
        ...(args.audience === "private"
          ? [
              {
                type: "button" as const,
                text: {
                  type: "plain_text" as const,
                  text: "Share with workspace",
                },
                action_id: SLACK_ARTIFACT_SHARE_ACTIONS.organization,
                value: args.token,
              },
            ]
          : []),
        {
          type: "button",
          text: { type: "plain_text", text: "Make public" },
          action_id: SLACK_ARTIFACT_SHARE_ACTIONS.public,
          value: args.token,
        },
      ],
    },
    {
      type: "context",
      elements: [
        {
          type: "plain_text",
          text: "Applies to current channel members. Later joins and departures do not change access.",
        },
      ],
    },
  ];
}
