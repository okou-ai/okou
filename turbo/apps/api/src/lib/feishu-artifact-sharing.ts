import { object, string, uuid, url, enum as zEnum } from "zod";
import { channelSharingCardTokens } from "./channel-sharing-card-token";

export const FEISHU_ARTIFACT_SHARE_ACTION = "artifact_channel_share";
const stateSchema = object({
  installationId: uuid(),
  tenantKey: string().min(1),
  openId: string().min(1),
  chatId: string().min(1),
  messageId: string().min(1),
  previewToken: string().min(1),
  url: url(),
  kind: zEnum(["file", "site"]),
  id: uuid(),
  userId: string().min(1),
  orgId: string().min(1),
});
export type FeishuArtifactShareState = ReturnType<typeof stateSchema.parse>;

export const {
  sign: signFeishuArtifactShare,
  verify: verifyFeishuArtifactShare,
} = channelSharingCardTokens("feishu-artifact-sharing-v1", stateSchema);

export function feishuArtifactCard(args: {
  readonly title: string;
  readonly text: string;
  readonly url?: string;
  readonly imageKey?: string;
  readonly share?: {
    readonly token: string;
    readonly audience: "private" | "organization";
  };
}): Readonly<Record<string, unknown>> {
  const actions = args.share
    ? [
        { label: "Share with current chat members", audience: "channel" },
        ...(args.share.audience === "private"
          ? [{ label: "Share with workspace", audience: "organization" }]
          : []),
        { label: "Make public", audience: "public" },
      ]
    : [];
  return {
    schema: "2.0",
    config: {
      update_multi: true,
      width_mode: "default",
      summary: { content: args.title },
    },
    header: {
      title: { tag: "plain_text", content: args.title.slice(0, 150) },
      template: "blue",
    },
    body: {
      elements: [
        { tag: "div", text: { tag: "plain_text", content: args.text } },
        ...(args.imageKey
          ? [
              {
                tag: "img",
                img_key: args.imageKey,
                alt: { tag: "plain_text", content: "Artifact preview" },
                mode: "fit_horizontal",
              },
            ]
          : []),
        ...actions.map((action) => {
          return {
            tag: "button",
            text: { tag: "plain_text", content: action.label },
            type: action.audience === "channel" ? "primary_filled" : "default",
            behaviors: [
              {
                type: "callback",
                value: {
                  action: FEISHU_ARTIFACT_SHARE_ACTION,
                  token: args.share?.token,
                  audience: action.audience,
                },
              },
            ],
          };
        }),
        ...(args.url
          ? [
              {
                tag: "button",
                text: { tag: "plain_text", content: "Open artifact" },
                behaviors: [{ type: "open_url", default_url: args.url }],
              },
            ]
          : []),
      ],
    },
  };
}
