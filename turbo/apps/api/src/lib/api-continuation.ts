import { userMessageDocumentSchema } from "@okouai/api-contracts/validators/chat-threads";
import {
  object,
  literal,
  string,
  number,
  boolean,
  coerce,
  array,
  enum as enumeration,
  discriminatedUnion,
  type output,
} from "zod";

import { executionPackageSourcesSchema } from "./execution-package-sources";

const id = string().min(1);
const thread = Object.freeze({ orgId: id, userId: id, chatThreadId: id });
const sendPublication = Object.freeze({
  ...thread,
  eventId: id,
  touch: boolean(),
  touchedAt: coerce.date(),
  sortEventId: id.optional(),
  clientEventId: id.optional(),
  syncThroughSeqId: number().optional(),
});
// Preserve source identities selected at admission. Credential values and
// authorization checks remain with the provider and the execution boundary.
const acceptedSources = object({
  packages: executionPackageSourcesSchema,
  providers: array(object({ id, type: string() })),
  rows: array(
    object({
      account: object({
        id,
        modelProviderId: id,
        type: string(),
        authMethod: string().nullable(),
        externalAccountId: string().nullable(),
        isActive: boolean(),
        needsReconnect: boolean(),
      }),
      secret: object({ name: string() }).nullable(),
    }),
  ),
});
export type AcceptedSources = output<typeof acceptedSources>;
const enqueue = object({
  eventId: id,
  committedAt: number(),
  requestReceivedAt: number().optional(),
});

export const slackLinkSharedEventSchema = object({
  type: literal("link_shared"),
  channel: string().min(1),
  message_ts: string().min(1),
  thread_ts: string().min(1).optional(),
  links: array(object({ url: string().min(1) })),
  user: string().min(1).optional(),
  is_bot_user_member: boolean().optional(),
  source: string().optional(),
  is_unfurl_refresh: boolean().optional(),
});

export type SlackLinkSharedEvent = output<typeof slackLinkSharedEventSchema>;

const channel = Object.freeze({
  ...thread,
  eventId: id,
  createdAt: coerce.date(),
});
const phoneReply = object({
  channel: enumeration(["imessage", "sms", "mms", "whatsapp"]),
  isGroup: boolean(),
  messageId: id,
  conversationId: string().nullable(),
  groupId: string().nullable(),
  agentphoneAgentId: id,
  fromNumber: string(),
  toNumber: string(),
});
export type PhoneReply = output<typeof phoneReply>;

const completion = Object.freeze({
  runId: id,
  orgId: id,
  userId: id,
  chatThreadId: id.nullable(),
  triggerSource: string().nullable(),
  status: enumeration(["completed", "failed"]),
  failureReason: string().nullable(),
  modelProvider: string().nullable(),
  modelRuntimeProvider: string().nullable(),
  selectedModel: string().nullable(),
  lastEventSequence: number().nullable(),
  autonomyBudget: number().nullable(),
  completedAt: coerce.date(),
  marker: object({ id, message: string().optional() }).nullable(),
});

// Stored in PostgreSQL only. A Workflow receives a UUID, never the input,
// a credential, or a captured request graph. Keep old decoders during rollout.
export const continuationSchema = discriminatedUnion("kind", [
  object({
    kind: literal("normal-send"),
    sources: acceptedSources.optional(),
    ...sendPublication,
    enqueueCommit: enqueue.optional(),
    lease: object({
      claimId: id,
      queuedAt: coerce.date(),
      claimExpiresAt: coerce.date(),
    }).optional(),
  }),
  object({ kind: literal("web-send-publication"), ...sendPublication }),
  object({
    kind: literal("web-run-activation"),
    ...thread,
    runId: id,
    threadHidden: boolean(),
  }),
  object({
    kind: literal("warm-memory-archive"),
    orgId: id,
    userId: id,
    runId: id,
    versionId: id,
  }),
  object({
    kind: literal("template-usage"),
    ...thread,
    runId: id,
    sourceEventId: id,
    timestamp: id,
    templates: array(
      object({
        template_category: id,
        template_source: id,
        template_id: id,
        template_slug: string(),
        workflow_category: string().optional(),
        color_system_id: string().optional(),
        output_format: string().optional(),
      }),
    ).readonly(),
  }),
  object({
    kind: literal("workflow-input"),
    ...thread,
    enqueueCommit: enqueue.optional(),
  }),
  object({ kind: literal("pick-thread"), orgId: id, chatThreadId: id }),
  object({ kind: literal("pick-org"), orgId: id }),
  object({
    kind: literal("runner-cancel"),
    runId: id,
    runnerGroup: id,
    mode: enumeration(["cooperative", "hard"]),
  }),
  object({
    kind: literal("slack-unfurl"),
    workspaceId: id,
    event: slackLinkSharedEventSchema,
  }),
  object({
    kind: literal("slack-sharing-prompt"),
    eventId: id.optional(),
    workspaceId: id,
    slackUserId: id,
    channelId: id,
    messageTs: id,
    threadTs: id.optional(),
    urls: array(id),
  }),
  object({
    kind: literal("teams-queue"),
    ...channel,
    waitPayload: object({
      serviceUrl: id,
      conversationId: id,
      activityId: string().nullable(),
      tenantId: id,
    }),
  }),
  object({
    kind: literal("agentphone-queue"),
    ...channel,
    waitPayload: phoneReply,
  }),
  object({
    kind: literal("telegram-queue"),
    ...channel,
    waitPayload: object({
      chatId: id,
      replyToMessageId: number(),
    }),
  }),
  object({ kind: literal("terminal-delivery"), ...completion }),
  object({ kind: literal("terminal-settlement"), ...completion }),
  object({ kind: literal("onboarding"), jobId: id }),
  object({ kind: literal("slack-ingress"), ingressId: id }),
  object({ kind: literal("feishu-ingress"), ingressId: id }),
  object({ kind: literal("discord-ingress"), ingressId: id }),
  object({
    kind: literal("model-recovery"),
    ...thread,
    eventId: id,
    selectedModel: id,
    contextType: enumeration([
      "slack",
      "discord",
      "feishu",
      "teams",
      "telegram",
      "agentphone",
      "email",
      "wechat",
    ]),
    createdAt: coerce.date(),
  }),
  object({
    kind: literal("launch-observations"),
    ...thread,
    runId: id,
    userMessage: userMessageDocumentSchema,
    titled: boolean(),
    prompt: string(),
    incompleteRequests: array(string()).readonly(),
  }),
  object({
    kind: literal("terminal-push"),
    ...thread,
    runId: id,
    prompt: string(),
    result: discriminatedUnion("status", [
      object({
        status: literal("completed"),
        lastResultText: string().nullish(),
      }),
      object({
        status: literal("failed"),
        displayErrorMessage: string(),
      }),
    ]),
  }),
]);
export type ApiContinuation = output<typeof continuationSchema>;
export type WakeApiTask = (
  taskId: string,
  execute: () => Promise<string>,
) => Promise<void>;
