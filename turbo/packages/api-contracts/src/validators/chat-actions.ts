import {
  array,
  boolean,
  discriminatedUnion,
  enum as zEnum,
  int,
  record,
  iso,
  literal,
  object,
  string,
  uuid,
  union,
  type infer as Infer,
  email,
} from "zod";

import { workspaceAction, workspaceOAuthSchema } from "./workspace-operation";
import { remoteBatchItems } from "../validators/remote-device-approval";
import { computerAccessDurationSchema } from "../validators/computer-access";
import { userPermissionGrantBatchItemsSchema } from "../validators/user-permission-grants";
import { connectorAccountTargetSchema } from "../validators/connector-accounts";
import { customConnectorSlugSchema } from "../validators/custom-connectors";
import { connectorSlugSchema } from "../contracts/connector-identity";
import { elicitationActionPayloadSchema } from "../validators/mcp-elicitation";
import { mcpElicitationConsumedSchema } from "../contracts/mcp-elicitation-schemas";
import { gmailAutomationEventConfigSchema } from "../validators/gmail-automation";

import {
  driveAnswerSchema,
  driveApprovalSchema,
  driveOAuthReviewSchema,
} from "./drive-review";

const id = uuid();
const driveFolderId = string().regex(/^[a-zA-Z0-9_-]{1,256}$/u);
const drive = object({
  actionType: literal("drive.upload"),
  arguments: object({
    connectionId: id,
    folderId: driveFolderId,
    fileIds: array(id)
      .min(1)
      .max(100)
      .refine((ids) => {
        return (
          new Set(
            ids.map((value) => {
              return value.toLowerCase();
            }),
          ).size === ids.length
        );
      }),
  }).strict(),
}).strict();

// The member reviews a server snapshot. Only opaque file and folder IDs are
// accepted from the Run and the browser cannot submit a different destination.
const driveUpload = object({
  folderId: driveFolderId,
  folderName: string().min(1).optional(),
  email: email(),
  account: string(),
  memberConnectionId: id.optional(),
  files: array(
    object({
      id,
      name: string().min(1),
      size: int().positive(),
      revision: string(),
      resumable: boolean(),
    }),
  ).min(1),
});
// Drive member confirmations use the standard respond/accept envelope.
// Only these flat fields belong to the reply. The server chooses the file.
const revision = int().nonnegative();
export const driveReviewContentSchema = union([
  object({ revision, authorizedConnectionId: id.optional() }).strict(),
  driveAnswerSchema.extend({ revision }).strict(),
]);
export type DriveReviewContent = Infer<typeof driveReviewContentSchema>;
export const driveProgressSchema = object({
  revision: int().nonnegative(),
  files: record(
    id,
    zEnum([
      "queued",
      "uploading",
      "uploaded",
      "failed",
      "unconfirmed",
      "refused",
      "review",
    ]),
  ),
  review: object({
    fileId: id,
    approval: driveApprovalSchema.optional(),
    oauth: driveOAuthReviewSchema.optional(),
  }).optional(),
});
export type DriveProgress = Infer<typeof driveProgressSchema>;
const remote = object({
  actionType: literal("remote.access"),
  arguments: object({ items: remoteBatchItems }).strict(),
}).strict();
const permission = object({
  actionType: literal("connector.permission"),
  arguments: object({ items: userPermissionGrantBatchItemsSchema }).strict(),
}).strict();
const account = object({
  actionType: literal("connector.account"),
  arguments: object({
    target: connectorAccountTargetSchema,
    connectionId: id,
  }).strict(),
}).strict();
const connect = object({
  actionType: literal("connector.connect"),
  arguments: object({
    connectorSlug: connectorSlugSchema.or(customConnectorSlugSchema).or(
      string()
        .regex(/^custom:/u)
        .refine((value) => {
          return uuid().safeParse(value.slice(7)).success;
        }),
    ),
    connectionId: id.optional(),
  }).strict(),
}).strict();
const mail = object({
  actionType: literal("email.review"),
  arguments: object({ batchId: id })
    .strict()
    .or(object({ draftId: id }).strict()),
}).strict();
const browser = object({
  actionType: literal("browser.authorize"),
  arguments: object({}).strict(),
}).strict();
const channel = object({
  actionType: literal("channel.connect"),
  arguments: object({
    channel: zEnum([
      "slack",
      "discord",
      "telegram",
      "teams",
      "feishu",
      "lark",
      "wechat",
      "whatsapp",
      "email",
      "agentphone",
      "github",
    ]),
  }).strict(),
}).strict();
const bank = object({
  actionType: literal("bank.access"),
  arguments: object({ reason: string().trim().min(1).max(500) }).strict(),
}).strict();
const elicitation = object({
  actionType: literal("mcp.elicitation"),
  arguments: object({
    elicitationId: id,
    payload: elicitationActionPayloadSchema,
  }).strict(),
}).strict();
const trigger = object({
  actionType: literal("gmail.trigger"),
  arguments: object({
    workflowId: id,
    eventConfig: gmailAutomationEventConfigSchema,
    mailbox: email().optional(),
  }).strict(),
}).strict();
const attachment = object({
  actionType: literal("gmail.attachment"),
  arguments: object({
    connectionId: id,
    messageId: string().regex(/^[a-f0-9]{1,32}$/iu),
    sender: email(),
    filenames: array(
      string()
        .trim()
        .min(1)
        .max(255)
        .regex(/^[^\p{Cc}\p{Cf}\p{Cs}\\/\uFFFD]+$/u),
    )
      .min(1)
      .max(10)
      .refine((files) => {
        return new Set(files).size === files.length;
      }),
  }).strict(),
}).strict();
const walletConnect = object({
  actionType: literal("wallet.connect"),
  arguments: object({}).strict(),
}).strict();
const wallet = object({
  actionType: literal("wallet.approval"),
  arguments: object({ requestId: id }).strict(),
}).strict();
const reset = object({
  actionType: literal("subscription.reset"),
  arguments: object({ accountId: id }).strict(),
}).strict();

const publicAction = discriminatedUnion("actionType", [
  remote,
  permission,
  account,
  connect,
  object({
    actionType: literal("connector.authorize"),
    arguments: object({ attemptId: id }).strict(),
  }).strict(),
  mail,
  browser,
  channel,
  bank,
  elicitation,
  walletConnect,
  wallet,
  reset,
  trigger,
  attachment,
]);
export const chatActionSchema = discriminatedUnion("actionType", [
  ...publicAction.options,
  workspaceAction,
  drive,
]);
export type ChatAction = Infer<typeof chatActionSchema>;
// Groups are a presentation of the server-verified scope. Decisions still
// address the whole request, never a client-selected subset of rows.
const detailGroup = object({
  type: literal("group"),
  icon: string().optional(),
  title: string().min(1),
  description: string().optional(),
  items: array(
    object({
      label: string().min(1),
      icon: string().optional(),
      description: string().optional(),
    }).strict(),
  ).min(1),
  previewCount: int().nonnegative(),
}).strict();

const publicDialog = object({
  driveUpload: driveUpload.optional(),
  driveProgress: driveProgressSchema.optional(),
  connectorTarget: connectorAccountTargetSchema.optional(),
  title: string().min(1),
  description: string(),
  details: array(string()),
  groups: array(detailGroup).optional(),
  reviewRequired: boolean(),
  actions: array(
    discriminatedUnion("id", [
      object({
        id: literal("approve"),
        durations: array(computerAccessDurationSchema),
      }).strict(),
      object({ id: literal("deny") }).strict(),
      object({ id: literal("open") }).strict(),
      object({ id: literal("respond") }).strict(),
      object({ id: literal("continue") }).strict(),
    ]),
  ),
}).strict();
// Only the signed-in Web review resolves OAuth. Installed clients keep the
// established member confirmation and can open its original review URL.
export const chatActionDialogSchema = publicDialog.extend({
  actions: array(
    discriminatedUnion("id", [
      ...publicDialog.shape.actions.element.options,
      object({
        id: literal("workspace"),
        oauth: workspaceOAuthSchema,
      }).strict(),
    ]),
  ),
});
export type ChatActionDialog = Infer<typeof chatActionDialogSchema>;
export const chatActionDecisionSchema = discriminatedUnion("choice", [
  object({
    choice: literal("approve"),
    duration: computerAccessDurationSchema.optional(),
    reviewedPolicy: string().max(100).optional(),
  }).strict(),
  object({ choice: literal("deny") }).strict(),
  object({ choice: literal("open") }).strict(),
  object({
    choice: literal("respond"),
    answer: mcpElicitationConsumedSchema.shape.answer,
    token: id.optional(),
  }).strict(),
  object({
    choice: literal("continue"),
    authorizedConnectionId: id.optional(),
  }).strict(),
  object({ choice: literal("workspace"), authorizedConnectionId: id }).strict(),
]);
export type ChatActionDecision = Infer<typeof chatActionDecisionSchema>;
// Agent copy is an explanation of the task. The server always supplies the
// actual grant, destinations, presentation of scope and available decisions.
function line(max: number) {
  return string()
    .trim()
    .min(1)
    .max(max)
    .regex(/^[^\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]+$/u);
}
export const approvalPresentationSchema = object({
  title: line(64),
  description: line(160).optional(),
  details: array(line(120)).min(1).max(3).optional(),
  groups: array(
    object({
      title: line(64),
      items: array(object({ label: line(96) }).strict())
        .min(1)
        .max(5),
    }).strict(),
  )
    .min(1)
    .max(2)
    .optional(),
}).strict();
export type ApprovalPresentation = Infer<typeof approvalPresentationSchema>;

export const createSchema = object({
  schemaVersion: literal(1),
  request: chatActionSchema,
  presentation: approvalPresentationSchema.optional(),
  resumePrompt: string()
    .trim()
    .min(1)
    .refine((value) => {
      return [...value].length <= 200;
    })
    .optional(),
}).strict();
export type CreateChatAction = Infer<typeof createSchema>;
export const chatActionViewSchema = object({
  actionId: id,
  schemaVersion: literal(1),
  request: publicAction,
  threadId: id.nullable(),
  dialog: publicDialog,
  status: zEnum([
    "pending",
    "approved",
    "denied",
    "expired",
    "completed",
    "cancelled",
  ]),
  expiresAt: iso.datetime(),
  continued: boolean(),
}).strict();
export type ChatActionView = Infer<typeof chatActionViewSchema>;
