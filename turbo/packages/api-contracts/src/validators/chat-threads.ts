import { readDeviceTarget } from "./device-id";
import {
  localAgentMentionSchema,
  localAgentTarget,
} from "./local-agent-mention";
import { isChatRunReference } from "../contracts/chat-run-reference";
import {
  externalMessageSourceKinds,
  readStoredMessageParts,
} from "../contracts/stored-message-parts";
import { MAX_VOICE_CLIPS } from "../contracts/voice-clips";
import {
  modelSettingsPatchSchema,
  modelSettingsSchema,
  reasoningEffortSchema,
} from "../contracts/model-reasoning-effort";
import {
  array,
  boolean,
  discriminatedUnion,
  iso,
  literal,
  number,
  preprocess,
  object,
  record,
  string,
  url,
  uuid,
  enum as zEnum,
  unknown as zUnknown,
  type infer as zInfer,
  type ZodType,
} from "zod";
import { requireUserMessageForDraftAttachments } from "../contracts/draft-user-message";

/** Maximum run ids accepted by one chat thread usage request. */
export const CHAT_THREAD_USAGE_RUN_LIMIT = 100;

export const MODEL_FIRST_SELECTION_PROVIDER_ID =
  "00000000-0000-4000-8000-000000000000";

/**
 * Attachment metadata persisted in chat_threads.draft_attachments.
 *
 * `url` is the public artifact CDN URL.
 * Historically this stored a 7-day presigned URL that could silently expire
 * while drafts sat in the DB; the public artifact URL removes that footgun.
 */
export const persistedAttachmentSchema = object({
  id: string(),
  url: string(),
  filename: string(),
  contentType: string(),
  size: number(),
});

export const RECENT_CHAT_THREAD_LIMIT = 6;

export const indicatorSchema = zEnum(["active", "unread"]);

/**
 * Bounded presentation indicators for the caller's threads in the current
 * workspace, optionally restricted to one Project.
 * `active` reflects eligible pending/running Runs. `unread` reflects a Run
 * terminal marker newer than the thread's read watermark, including completed,
 * failed and cancelled outcomes. It does not establish successful completion.
 * Thread active takes precedence over unread.
 *
 * Each read covers up to 50 active threads and the newest 50 eligible unread
 * threads from the past seven days, within the requested scope. The opt-in
 * selects unread watermarks independently of the active window. A thread in
 * both windows shows activity and still has an unread watermark.
 * Missing entries do not prove inactivity, completion, complete output or
 * that all messages are read. No refresh deadline or eventual appearance is
 * guaranteed for excluded entries.
 *
 * To establish a known Run's outcome, inspect the known thread's public event
 * rows for its matching runId and run.completed, run.failed or run.cancelled.
 * Read the snapshot archive when present and follow paired-cursor pages through
 * chatThreadEventsContract. If matching evidence is unavailable, retain
 * uncertainty; an activity summary is not exact lifecycle evidence. Reading
 * indicators or event history does not advance the thread's read watermark.
 */
export const indicatorsSchema = object({
  threads: record(uuid(), indicatorSchema),
  /** Latest unread terminal marker. With includeActiveUnread, threads can also be active. */
  unreadAt: record(uuid(), iso.datetime()),
  /** Project queries report whether the unread window includes every eligible thread. */
  unreadComplete: boolean().optional(),
  /** Visible, unmuted workspace chats ordered by latest Run end, including failures and cancellations. */
  recentThreadIds: array(uuid()).max(RECENT_CHAT_THREAD_LIMIT).optional(),
});

export const chatThreadEventIdSchema = uuid();
export const chatThreadServiceTierSchema = zEnum(["priority", "ultrafast"]);
const persistedChatThreadServiceTierSchema = chatThreadServiceTierSchema
  .nullable()
  .default(null);

export const chatThreadWorkspacePathSchema = string()
  .trim()
  .min(1)
  .max(1024)
  .refine((value) => {
    return (
      !value.includes("\0") && !value.includes("\r") && !value.includes("\n")
    );
  }, "Workspace path must not contain control characters");

export const chatThreadWorkspaceSchema = object({
  deviceId: uuid(),
  path: chatThreadWorkspacePathSchema,
}).strict();

// Rehydrate older R2 snapshots and cached events, discarding the wire alias.
// Remove after old writers retire and those records are rewritten or expire.
export const storedWorkspace = preprocess(
  readDeviceTarget,
  object(chatThreadWorkspaceSchema.shape),
);

export const chatThreadSnapshotProjectionSchema = object({
  id: uuid(),
  /**
   * Pre-Project snapshots and API writers omit membership. Require it only after
   * retained snapshots are rewritten and those API rollback targets retire (#44591).
   */
  projectId: uuid().nullable().optional(),
  title: string().nullable(),
  sortAt: string(),
  createdAt: string(),
  updatedAt: string(),
  pinnedAt: string().nullable(),
  // Optional for existing snapshots and browser caches without manual ordering.
  pinOrder: string().nullable().optional(),
  archived: boolean(),
  hidden: boolean().optional(),
  muted: boolean().optional(),
  // Sparse snapshot flag. Only nonempty owner drafts need a field.
  hasDraft: boolean().optional(),
  renamedAt: string().nullable(),
  selectedModel: string().nullable().default(null),
  modelSettings: modelSettingsSchema.optional(),
  /** Legacy pre-GA projection. Ignored by current clients. */
  reasoningEffort: reasoningEffortSchema.nullable().optional(),
  serviceTier: persistedChatThreadServiceTierSchema,
  /** Optional only while retained R2 snapshots predate workspace metadata. */
  workspace: storedWorkspace.nullable().optional(),
  /** Wire-compat only for installed mobile clients; always null from current API. */
  computerUseHostId: uuid().nullable().default(null),
  /** Wire-compat only for installed mobile clients; always true from current API. */
  cloudBrowserEnabled: boolean().optional(),
});

export const chatThreadSnapshotArchiveSchema = object({
  chatThreads: array(chatThreadSnapshotProjectionSchema),
});

const ordinaryChatThreadEventSchema = object({
  id: chatThreadEventIdSchema,
  /** Server-assigned strict position within the user/org event stream. */
  seqId: number().int().positive(),
  kind: zEnum([
    "created",
    "renamed",
    "deleted",
    "pinned",
    "unpinned",
    "model_selection_updated",
    "service_tier_updated",
    "computer_use_host_updated",
    "sort_touched",
    "archived",
    "unarchived",
  ]),
  chatThreadId: uuid(),
  projectId: uuid().nullable().optional(),
  title: string().nullable(),
  // On sort_touched, this changes pin rank instead of activity recency.
  pinOrder: string().nullable().optional(),
  /** On sort_touched, a metadata-only mute change, not an activity touch. */
  muted: boolean().optional(),
  hasDraft: boolean().optional(),
  /** System visibility metadata; omitted events leave it unchanged. */
  hidden: boolean().optional(),
  selectedModel: string().nullable().default(null),
  /** Full map is present on created events. */
  modelSettings: modelSettingsSchema.optional(),
  /** Later updates change at most one model entry. */
  modelSettingsPatch: modelSettingsPatchSchema.optional(),
  /** Legacy pre-GA projection. Ignored by current clients. */
  reasoningEffort: reasoningEffortSchema.nullable().optional(),
  serviceTier: persistedChatThreadServiceTierSchema,
  /** On created and sort_touched, carries the thread's Desktop workspace binding. */
  workspace: storedWorkspace.nullable().optional(),
  /** Wire-compat only for installed mobile clients; always null from current API. */
  computerUseHostId: uuid().nullable().default(null),
  /** Wire-compat only for installed mobile clients; always true from current API. */
  cloudBrowserEnabled: boolean().optional(),
  createdAt: string(),
});

export const chatThreadEventSchema = discriminatedUnion("kind", [
  ordinaryChatThreadEventSchema,
  ordinaryChatThreadEventSchema.extend({
    kind: literal("project_updated"),
    projectId: uuid().nullable(),
  }),
]);

export const presentationGenerationTemplateRequestSchema = object({
  type: literal("presentation"),
  selection: object({
    templateId: string().min(1),
    outputFormat: zEnum(["html", "pptx"]).optional(),
    colorSystemId: string().min(1).optional(),
    previewUrl: url().optional(),
  }).strict(),
});

const avatarVideoAspectRatioSchema = zEnum(["portrait", "landscape", "square"]);
const avatarVideoVoiceIdSchema = string()
  .trim()
  .min(1)
  .max(200)
  .regex(/^[A-Za-z0-9._:-]+$/);

/**
 * Talking-avatar parameters. Unrelated to text-to-video despite sharing the
 * "video" envelope.
 *
 * What keeps this envelope shared is persisted data, not client parsing: avatar
 * selections have always been stored as `type: "video"` with the product
 * encoded in `stylePresetId`, and those rows are customer data. Splitting them
 * apart would need the backfill and phasing in
 * `docs/deployment-compatibility.md` first.
 */
export const avatarGenerationOptionsSchema = object({
  titleSnapshot: string().trim().min(1),
  previewUrl: url(),
  voiceId: avatarVideoVoiceIdSchema,
  aspectRatio: avatarVideoAspectRatioSchema,
}).partial();

export const videoGenerationTemplateRequestSchema = object({
  type: literal("video"),
  selection: object({
    stylePresetId: string().min(1),
    avatarOptions: avatarGenerationOptionsSchema.optional(),

    /**
     * Historical flat fields stay parseable because messages and persisted
     * drafts written before avatarOptions was introduced only carry this
     * shape. Dropping them here would strip those selections on parse;
     * retaining the nested schema alone does not preserve those values.
     *
     * @deprecated Read-only fallback; write avatarOptions.titleSnapshot.
     */
    titleSnapshot: string().trim().min(1).optional(),
    /** @deprecated Read-only fallback; write avatarOptions.previewUrl. */
    previewUrl: url().optional(),
    /** @deprecated Read-only fallback; write avatarOptions.voiceId. */
    voiceId: avatarVideoVoiceIdSchema.optional(),
    /** @deprecated Read-only fallback; write avatarOptions.aspectRatio. */
    aspectRatio: avatarVideoAspectRatioSchema.optional(),
  }),
});

/**
 * Intro Video selections written before the product was removed.
 *
 * Read-only. No surface produces this type any more and the prompt builder
 * ignores it, so it contributes no behaviour. It stays in the union because
 * `chat_events` is append-only — `chat_events_reject_update` blocks UPDATE, so
 * the rows can be neither rewritten nor migrated. Dropping the arm makes
 * `userMessageDocumentSchema.parse` throw for every archived message carrying
 * one, which 500s thread sharing and user export. `selection` is unread.
 */
const retiredIntroVideoGenerationTemplateRequestSchema = object({
  type: literal("intro-video"),
  selection: zUnknown(),
});

export const illustrationGenerationTemplateRequestSchema = object({
  type: literal("illustration"),
  selection: object({
    illustrationStyleId: string().min(1),
  }),
});

export const workflowGenerationTemplateRequestSchema = object({
  type: literal("workflow"),
  selection: object({
    workflowTemplateId: string().min(1),
  }),
});

const documentGenerationTemplateRequestSchema = object({
  type: literal("document"),
  selection: object({ documentTemplateId: string().min(1) }).strict(),
});

export const websiteGenerationTemplateRequestSchema = object({
  type: literal("website"),
  selection: object({
    websiteTemplateId: string().min(1),
  }).strict(),
});

/**
 * A template the member's own organization compiled from a file it uploaded.
 *
 * One arm for the whole catalog rather than one per kind: what the template
 * produces is already on its row, and a selection that restated it could
 * disagree with what the reverse run actually wrote. The row id needs no
 * namespace prefix the way a presentation selection does — this arm is the
 * namespace, so it cannot collide with a built-in slug.
 */
const customGenerationTemplateRequestSchema = object({
  type: literal("custom"),
  selection: object({
    userTemplateId: uuid(),
  }).strict(),
});

export const generationTemplateRequestSchema = discriminatedUnion("type", [
  presentationGenerationTemplateRequestSchema,
  customGenerationTemplateRequestSchema,
  videoGenerationTemplateRequestSchema,
  retiredIntroVideoGenerationTemplateRequestSchema,
  illustrationGenerationTemplateRequestSchema,
  workflowGenerationTemplateRequestSchema,
  websiteGenerationTemplateRequestSchema,
  documentGenerationTemplateRequestSchema,
]);

const userMessageVoicePartSchema = object({
  type: literal("voice"),
  clips: array(object({ fileId: uuid() }).strict())
    .min(1)
    .max(MAX_VOICE_CLIPS),
}).strict();

const userMessageTextPartSchema = object({
  type: literal("text"),
  text: string().min(1),
}).strict();

const userMessageChatThreadPartSchema = object({
  type: literal("chat_thread"),
  threadId: uuid(),
  titleSnapshot: string().min(1),
}).strict();

export const artifactMentionSchema = object({
  type: literal("artifact"),
  /** Catalog row identity, not the backing file, site or shared-thread ID. */
  artifactId: uuid(),
  titleSnapshot: string().min(1),
}).strict();

// PostgreSQL JSONB cannot store NUL or unpaired UTF-16 surrogates.
const computerReferenceName = string()
  .min(1)
  .refine((name) => {
    return !name.includes("\0") && !/\p{Surrogate}/u.test(name);
  }, "Computer and Chrome profile names must be valid Unicode without NUL");

const selectedChromeProfiles = array(
  object({ profileId: uuid(), name: computerReferenceName.max(80) }).strict(),
)
  .min(1)
  .max(32)
  .optional();

const remoteDeviceNameSchema = computerReferenceName.max(120);

export const remoteDeviceMentionSchema = object({
  chromeProfiles: selectedChromeProfiles,
  type: literal("remote_device"),
  deviceId: uuid(),
  nameSnapshot: remoteDeviceNameSchema,
}).strict();

export const projectMentionSchema = object({
  type: literal("project"),
  projectId: uuid(),
  nameSnapshot: string().min(1).max(120),
}).strict();

export const workspaceFileMentionSchema = object({
  type: literal("workspace_file"),
  workspaceId: uuid(),
  path: string().min(1).max(4096),
  entryKind: zEnum(["file", "directory"]),
}).strict();

export const workspaceSkillMentionSchema = object({
  type: literal("workspace_skill"),
  workspaceId: uuid(),
  name: string().trim().min(1).max(120),
  path: string().min(1).max(2048),
  scope: zEnum(["workspace", "personal"]),
}).strict();

const userMessageTemplatePartSchema = object({
  type: literal("template"),
  titleSnapshot: string().min(1),
  template: generationTemplateRequestSchema,
}).strict();

const inlineReferences = [
  userMessageChatThreadPartSchema,
  userMessageTemplatePartSchema,
  projectMentionSchema,
  artifactMentionSchema,
  workspaceFileMentionSchema,
  workspaceSkillMentionSchema,
] as const;

const noteParts = [
  userMessageTextPartSchema,
  ...inlineReferences,
  remoteDeviceMentionSchema,
] as const;
export const feedbackNotePartSchema = discriminatedUnion("type", [
  ...noteParts,
  localAgentMentionSchema,
]);

const feedbackRangeSchema = object({
  /** UTF-16 code-unit offset, compatible with JavaScript String.slice. */
  start: number().int().nonnegative(),
  /** Exclusive UTF-16 code-unit offset. */
  end: number().int().positive(),
})
  .strict()
  .refine(
    (range) => {
      return range.end > range.start;
    },
    { path: ["end"], message: "Feedback range end must be after start" },
  );

const userMessageExternalSourcePartSchema = object({
  type: literal("source"),
  kind: zEnum(externalMessageSourceKinds),
  href: url().optional(),
}).strict();

const userMessageMcpSourcePartSchema = object({
  type: literal("source"),
  kind: literal("mcp"),
  /** OAuth client ID, assigned only by the MCP server, never by a caller. */
  clientId: string()
    .min(1)
    .max(2048)
    .refine((value) => {
      return value.trim().length > 0;
    }),
  /** Display name captured with this message; absent if metadata was unavailable. */
  clientName: string().trim().min(1).max(120).optional(),
}).strict();

const userMessageSourcePartSchema = discriminatedUnion("kind", [
  userMessageExternalSourcePartSchema,
  userMessageMcpSourcePartSchema,
]);

const sharedContentParts = [
  userMessageChatThreadPartSchema.extend({ runId: uuid().optional() }),
  userMessageTemplatePartSchema,
  projectMentionSchema,
  userMessageSourcePartSchema,
  object({
    /** Client-authored context included in agent prompts, not visible text. */
    type: literal("additional_info"),
    text: string().min(1),
  }).strict(),
  object({
    type: literal("automation"),
    workflowName: string().min(1),
    workflowId: uuid().optional(),
    automationBrief: string().optional(),
  }).strict(),
  object({
    type: literal("file"),
    fileId: string().min(1),
    filenameSnapshot: string().min(1),
    contentType: string().min(1),
  }).strict(),
] as const;

function feedbackPart<Note extends ZodType>(note: Note) {
  return object({
    type: literal("feedback"),
    quote: string().min(1),
    note,
    eventId: string().min(1).optional(),
    range: feedbackRangeSchema.optional(),
    source: discriminatedUnion("type", [
      object({
        type: literal("mail"),
        id: string().min(1),
        status: zEnum(["draft", "sent"]),
        sentId: string().min(1).optional(),
      }).strict(),
      object({
        type: literal("artifact"),
        fileId: string().min(1),
        filenameSnapshot: string().min(1),
        artifactId: string().min(1).optional(),
      }).strict(),
    ]).optional(),
  })
    .strict()
    .refine(
      (feedback) => {
        return (
          (feedback.eventId === undefined) === (feedback.range === undefined)
        );
      },
      {
        message: "Feedback eventId and range must be provided together",
      },
    );
}
const feedbackPartSchema = feedbackPart(array(feedbackNotePartSchema));
const baseUserMessagePartSchemas = [
  userMessageTextPartSchema,
  ...sharedContentParts,
  feedbackPartSchema,
  userMessageVoicePartSchema,
] as const;

// A separate part lets older readers skip fork provenance without rejecting
// an unfamiliar field on the strict chat_thread shape.
const chatForkPartSchema = userMessageChatThreadPartSchema.extend({
  type: literal("chat_fork"),
  runId: uuid(),
  eventId: uuid(),
});

// Append new parts in both schemas so Kotlin keeps its existing variant names.
const contextParts = [
  artifactMentionSchema,
  workspaceFileMentionSchema,
  workspaceSkillMentionSchema,
  chatForkPartSchema,
] as const;
export const userMessageInputPartSchema = discriminatedUnion("type", [
  ...baseUserMessagePartSchemas,
  ...contextParts,
  remoteDeviceMentionSchema,
  localAgentMentionSchema,
]);

const userMessageModelPartSchema = object({
  type: literal("model"),
  selectedModel: string().min(1),
  serviceTier: chatThreadServiceTierSchema.optional(),
}).strict();

export const userMessagePartSchema = discriminatedUnion("type", [
  ...baseUserMessagePartSchemas,
  userMessageModelPartSchema,
  ...contextParts,
  remoteDeviceMentionSchema,
  localAgentMentionSchema,
]);

function validContextCount(parts: readonly { type: string; runId?: string }[]) {
  return (
    parts.filter((part) => {
      return (
        part.type === "source" ||
        part.type === "automation" ||
        isChatRunReference(part)
      );
    }).length <= 1
  );
}
const contextCountError = {
  message: "A user message may contain at most one non-content part",
};

function validModelCount(parts: readonly { type: string }[]) {
  return (
    parts.filter((part) => {
      return part.type === "model";
    }).length <= 1
  );
}

const modelCountError = {
  message: "A user message may contain at most one model part",
};

export const userMessageDocumentSchema = object({
  version: literal(1),
  parts: array(userMessagePartSchema)
    .refine(validContextCount, contextCountError)
    .refine(validModelCount, modelCountError),
}).strict();

export const userMessageInputDocumentSchema = object({
  version: literal(1),
  parts: array(userMessageInputPartSchema)
    .min(1)
    .refine(validContextCount, contextCountError),
}).strict();

// Existing clients still write this part. It cannot identify a named session,
// so omit it before persistence, just as the event reader omits unknown tags.
const unnamedAgentWrite = object({
  connectionId: uuid(),
  instanceId: uuid(),
  type: literal("local_agent"),
})
  .strict()
  .transform(() => {
    return null;
  });

function presentParts<T>(parts: (T | null)[]) {
  return parts.filter((part): part is T => {
    return part !== null;
  });
}

const writeParts = [
  userMessageTextPartSchema,
  ...sharedContentParts,
  feedbackPart(
    array(
      discriminatedUnion("type", [
        ...noteParts,
        unnamedAgentWrite,
        localAgentMentionSchema,
      ]),
    ).transform(presentParts),
  ),
  userMessageVoicePartSchema,
] as const;
const writeReferences = [
  ...contextParts,
  remoteDeviceMentionSchema,
  unnamedAgentWrite,
  localAgentMentionSchema,
] as const;
export const messageSendDocumentSchema = userMessageDocumentSchema.extend({
  parts: array(
    discriminatedUnion("type", [
      ...writeParts,
      userMessageModelPartSchema,
      ...writeReferences,
    ]),
  )
    .transform(presentParts)
    .refine(validContextCount, contextCountError)
    .refine(validModelCount, modelCountError),
});
export const draftWriteDocumentSchema = userMessageInputDocumentSchema.extend({
  parts: array(discriminatedUnion("type", [...writeParts, ...writeReferences]))
    .min(1)
    .transform(presentParts)
    .refine(validContextCount, contextCountError),
});

// Draft readers share a closed set of part types across Web and native.
// Keep the readable label and attach the target ID to that exact text span.
// Sends and stored documents retain the dedicated reference parts.
const draftText = userMessageTextPartSchema
  .extend({
    remoteDeviceId: uuid().optional(),
    chromeProfiles: selectedChromeProfiles,
  })
  .refine(
    (part) => {
      return (
        (!part.remoteDeviceId && !part.chromeProfiles) ||
        (Boolean(part.remoteDeviceId) &&
          part.text.startsWith("@") &&
          remoteDeviceNameSchema.safeParse(part.text.slice(1)).success)
      );
    },
    { message: "A computer draft span must include its @name label" },
  );
const draftNote = discriminatedUnion("type", [draftText, ...inlineReferences]);
const draftPart = discriminatedUnion("type", [
  draftText,
  ...sharedContentParts,
  feedbackPart(array(draftNote)),
  userMessageVoicePartSchema,
  ...contextParts,
]);
const draftDocument = userMessageInputDocumentSchema.extend({
  parts: array(draftPart).min(1).refine(validContextCount, contextCountError),
});

// Text spans are strict in existing readers. Keep targets on the extensible
// draft envelope, keyed by part index or "partIndex.noteIndex" for a quote.
// The labels remain readable, but are never used to look up a session.
const draftAgentSessions = record(
  string().regex(/^(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*))?$/),
  localAgentTarget,
);

function restoreDraftReference(
  part: zInfer<typeof draftNote>,
  target: zInfer<typeof localAgentTarget> | undefined,
): zInfer<typeof feedbackNotePartSchema> {
  if (target) return { type: "agent_session", ...target };
  if (part.type !== "text" || !part.remoteDeviceId) {
    return part;
  }
  return {
    type: "remote_device",
    deviceId: part.remoteDeviceId,
    ...(part.chromeProfiles && { chromeProfiles: part.chromeProfiles }),
    nameSnapshot: part.text.slice(1),
  };
}

/** Restore the structured message before editing or saving a projected draft. */
export function restoreDraftMessage({
  draftUserMessage: document,
  draftAgentSessions: sessions,
}: Pick<
  zInfer<typeof composerDraftSchema>,
  "draftUserMessage" | "draftAgentSessions"
>): zInfer<typeof userMessageInputDocumentSchema> | null {
  if (!document) return null;
  return {
    ...document,
    parts: document.parts.map((part, index) => {
      if (part.type === "text")
        return restoreDraftReference(part, sessions?.[index]);
      if (part.type === "feedback") {
        return {
          ...part,
          note: part.note.map((note, offset) => {
            return restoreDraftReference(
              note,
              sessions?.[`${index}.${offset}`],
            );
          }),
        };
      }
      return part;
    }),
  };
}

function draftReference(
  part: zInfer<typeof feedbackNotePartSchema>,
  sessions: zInfer<typeof draftAgentSessions>,
  key: string,
): zInfer<typeof draftNote> {
  if (part.type === "agent_session") {
    sessions[key] = { deviceId: part.deviceId, name: part.name };
    return { type: "text", text: `@${part.name}` };
  }
  if (part.type !== "remote_device") return part;
  return {
    type: "text" as const,
    text: "@" + part.nameSnapshot,
    remoteDeviceId: part.deviceId,
    ...(part.chromeProfiles && { chromeProfiles: part.chromeProfiles }),
  };
}

export function readStoredDraftMessage(value: unknown) {
  if (value == null) return { draftUserMessage: null };
  const message = readStoredMessageParts(value, "draft");
  if (
    typeof message === "object" &&
    message !== null &&
    "parts" in message &&
    Array.isArray(message.parts) &&
    message.parts.length === 0
  )
    return { draftUserMessage: null };
  const document = userMessageInputDocumentSchema.parse(message);
  const sessions: zInfer<typeof draftAgentSessions> = {};
  const draftUserMessage = {
    ...document,
    parts: document.parts.map((part, index): zInfer<typeof draftPart> => {
      if (part.type === "remote_device" || part.type === "agent_session") {
        return draftReference(part, sessions, String(index));
      }
      if (part.type !== "feedback") {
        return part;
      }
      return {
        ...part,
        note: part.note.map((note, offset) => {
          return draftReference(note, sessions, `${index}.${offset}`);
        }),
      };
    }),
  };
  return {
    draftUserMessage,
    ...(Object.keys(sessions).length > 0 && { draftAgentSessions: sessions }),
  };
}

const chatEventRecommendedFollowupShape = {
  prompt: string(),
  kind: zEnum(["talk", "generate", "workflow", "email"]),
  generationType: zEnum([
    "image",
    "video",
    "presentation",
    "website",
  ]).optional(),
};

export const chatFollowupsContentDocumentSchema = object({
  version: literal(1),
  followups: array(object(chatEventRecommendedFollowupShape).strict()),
}).strict();

export type ChatRecommendedFollowup = zInfer<
  typeof chatFollowupsContentDocumentSchema
>["followups"][number];
export type ChatFollowupsContentDocument = zInfer<
  typeof chatFollowupsContentDocumentSchema
>;

export function parseChatFollowupsContent(
  content: string | null,
): ChatFollowupsContentDocument | null {
  if (content === null) {
    return null;
  }

  try {
    const parsed: unknown = JSON.parse(content);
    const result = chatFollowupsContentDocumentSchema.safeParse(parsed);
    return result.success ? result.data : null;
  } catch {
    return null;
  }
}

export function resolveChatEventRecommendedFollowups(event: {
  readonly content: string | null;
}): readonly ChatRecommendedFollowup[] {
  const content = parseChatFollowupsContent(event.content);
  return content?.followups ?? [];
}

export function serializeChatFollowupsContent(
  followups: readonly ChatRecommendedFollowup[],
): string {
  const content: ChatFollowupsContentDocument = {
    version: 1,
    followups: [...followups],
  };
  return JSON.stringify(chatFollowupsContentDocumentSchema.parse(content));
}

// Sync metadata travels beside the existing message document on all three clients.
export const draftSnapshotSchema = object({
  epoch: number().int().nonnegative(),
  revision: number().int().nonnegative(),
  ydoc: string().min(1),
  signature: string().length(64),
});
export type DraftSnapshot = zInfer<typeof draftSnapshotSchema>;
export const draftReceiptSchema = object({
  sync: draftSnapshotSchema,
  refresh: boolean(),
});
export const draftWriteFields = {
  sync: draftSnapshotSchema.optional(),
  sent: boolean().optional(),
};

export const composerDraftSchema = object({
  sync: draftSnapshotSchema.optional(),
  draftUserMessage: draftDocument.nullable(),
  draftAgentSessions: draftAgentSessions.optional(),
  draftAttachments: array(persistedAttachmentSchema).nullable(),
})
  .superRefine(requireUserMessageForDraftAttachments)
  .refine(
    (draft) => {
      if (!draft.draftAgentSessions) return true;
      return Object.entries(draft.draftAgentSessions).every(([key, target]) => {
        const [index, offset] = key.split(".");
        const part = draft.draftUserMessage?.parts[Number(index)];
        const span =
          offset === undefined
            ? part
            : part?.type === "feedback"
              ? part.note[Number(offset)]
              : undefined;
        return (
          span?.type === "text" &&
          !span.remoteDeviceId &&
          span.text === `@${target.name}`
        );
      });
    },
    { message: "A session target must identify its exact draft text span" },
  );

export const suggestionPresetSchema = object({
  suggestion_id: uuid(),
  impression_id: uuid(),
  option_id: string().min(1).max(64),
  option_position: number().int().positive(),
});
export type SuggestionPreset = zInfer<typeof suggestionPresetSchema>;

export const chatThreadDraftSchema = composerDraftSchema.safeExtend({
  suggestionPreset: suggestionPresetSchema.optional(),
});
