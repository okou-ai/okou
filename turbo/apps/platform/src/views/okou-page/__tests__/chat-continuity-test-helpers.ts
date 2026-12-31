import type { infer as zInfer } from "zod";
import {
  composerDraftSchema,
  readStoredDraftMessage,
} from "@okouai/api-contracts/validators/chat-threads";
import {
  chatEventRowSchema,
  type ChatEventRow,
} from "@okouai/api-contracts/contracts/chat-event-rows";
import {
  chatThreadByIdContract,
  chatThreadDraftContract,
  chatThreadEventsContract,
  chatThreadMetadataContract,
  type ChatThreadSnapshotProjection,
  type PersistedAttachment,
  type UserMessageInputDocument,
  type UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { draftSyncFor } from "../../../mocks/handlers/api-chat-threads.ts";

import type { SetupPageAuth } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockChatEventRowContextType } from "./chat-event-test-helpers.ts";
import {
  cachedChatListEvents,
  chatListAuth,
  chatListThread,
  installActiveChatBoundaries,
  installChatListRunModels,
  installChatListStream,
  sidebarThreadLinks,
} from "./chat-list-test-helpers.ts";

type ChatThreadDraft = zInfer<typeof composerDraftSchema>;

interface ContinuityDraftPatch {
  readonly threadId: string;
  readonly draftUserMessage: UserMessageInputDocument | null;
  readonly draftAttachments: PersistedAttachment[] | null;
}

interface ContinuityWorkspaceOptions {
  readonly caseId: number;
  readonly threads: readonly ChatThreadSnapshotProjection[];
  readonly chatListRemoteGate?: Promise<void>;
  readonly drafts?: ReadonlyMap<string, ChatThreadDraft>;
  readonly beforeDraftResponse?: (threadId: string) => Promise<void>;
  readonly chatEventRows?: readonly ChatEventRow[];
  readonly resolveAttachment?: (
    fileId: string,
  ) => "available" | "missing" | Promise<"available" | "missing">;
}

interface ContinuityWorkspace {
  /**
   * Page stories must install the cache projection together with its identity.
   * Keeping these options inseparable prevents callers from falling back to
   * scheduler-dependent IndexedDB hydration before visible assertions.
   */
  readonly pageOptions: {
    readonly auth: Exclude<SetupPageAuth, null>;
    readonly cachedChatThreadEvents: ReturnType<typeof cachedChatListEvents>;
  };
  readonly draftPatches: ContinuityDraftPatch[];
  readonly setChatEventRows: (rows: readonly ChatEventRow[]) => void;
}

export function continuityThread(
  caseId: number,
  slot: number,
  title: string,
): ChatThreadSnapshotProjection {
  const timestamp = `2026-08-${((caseId % 20) + 1)
    .toString()
    .padStart(2, "0")}T0${slot}:00:00.000Z`;
  return chatListThread(caseId * 10 + slot, title, {
    createdAt: timestamp,
    updatedAt: timestamp,
    sortAt: timestamp,
  });
}

export function continuityAttachment(
  caseId: number,
  slot: number,
  filename: string,
  contentType = "text/plain",
  size = 32,
): PersistedAttachment {
  const suffix = caseId * 100 + slot;
  return {
    id: `f7000000-0000-4000-a000-${suffix.toString().padStart(12, "0")}`,
    url: `https://cdn.vm7.io/chat-continuity/${caseId}/${encodeURIComponent(filename)}`,
    filename,
    contentType,
    size,
  };
}

export function continuityEventRow(
  caseId: number,
  sequence: number,
  threadId: string,
  eventType: ChatEventRow["eventType"],
  options: {
    readonly payload?: ChatEventRow["payload"];
    readonly runId?: string;
  } = {},
): ChatEventRow {
  const threadSuffix = Number.parseInt(threadId.slice(-6), 10);
  const suffix = threadSuffix * 1000 + sequence;
  const second = (sequence % 60).toString().padStart(2, "0");
  return chatEventRowSchema.parse({
    id: `a8000000-0000-4000-a000-${suffix.toString().padStart(12, "0")}`,
    chatThreadId: threadId,
    eventType,
    payload: options.payload ?? null,
    runId: options.runId ?? null,
    revokesEventId: null,
    contextType: mockChatEventRowContextType(eventType),
    contextId: null,
    runEventSequenceNumber: null,
    runEventId: null,
    seqId: sequence,
    createdAt: `2026-08-${((caseId % 20) + 1)
      .toString()
      .padStart(2, "0")}T12:00:${second}.000Z`,
  });
}

export function continuityDraft(
  parts: readonly UserMessagePart[],
  attachments: readonly PersistedAttachment[] = [],
): ChatThreadDraft {
  const inputParts = parts.filter((part) => {
    return part.type !== "model";
  });
  const stored = {
    ...readStoredDraftMessage({ version: 1, parts: inputParts }),
    draftAttachments: attachments.length > 0 ? [...attachments] : null,
  };
  return {
    ...stored,
    sync: draftSyncFor(stored),
  };
}

export function textContinuityDraft(
  text: string,
  attachments: readonly PersistedAttachment[] = [],
): ChatThreadDraft {
  const parts: UserMessageInputDocument["parts"] = [];
  if (text.length > 0) {
    parts.push({ type: "text", text });
  }
  for (const attachment of attachments) {
    parts.push({
      type: "file",
      fileId: attachment.id,
      filenameSnapshot: attachment.filename,
      contentType: attachment.contentType,
    });
  }
  const stored = {
    ...readStoredDraftMessage({ version: 1, parts }),
    draftAttachments: attachments.length > 0 ? [...attachments] : null,
  };
  return {
    ...stored,
    sync: draftSyncFor(stored),
  };
}

export function draftPlainText(
  document: UserMessageInputDocument | null,
): string {
  if (!document) {
    return "";
  }
  return document.parts
    .flatMap((part) => {
      if (part.type === "text") {
        return [part.text];
      }
      if (part.type === "feedback") {
        return part.note.flatMap((notePart) => {
          return notePart.type === "text" ? [notePart.text] : [];
        });
      }
      return [];
    })
    .join("\n");
}

export function installContinuityWorkspace(
  context: TestContext,
  options: ContinuityWorkspaceOptions,
): ContinuityWorkspace {
  const auth = chatListAuth(200 + options.caseId);

  installChatListRunModels(context);
  installChatListStream(context, {
    caseId: options.caseId,
    snapshot: options.threads,
    remoteGate: options.chatListRemoteGate,
  });
  installActiveChatBoundaries(context);

  const threadById = new Map(
    options.threads.map((thread) => {
      return [thread.id, thread] as const;
    }),
  );
  const drafts = new Map(options.drafts ?? []);
  const draftSyncs = new Map<
    string,
    { epoch: number; revision: number; ydoc: string; signature: string }
  >();
  function syncForThread(threadId: string) {
    const existing = draftSyncs.get(threadId);
    if (existing) {
      return existing;
    }
    const initial = drafts.has(threadId)
      ? {
          epoch: 0,
          revision: 1,
          ydoc: "seed-1",
          signature: "1".padStart(64, "0"),
        }
      : {
          epoch: 0,
          revision: 0,
          ydoc: "AAA=",
          signature: "0".padStart(64, "0"),
        };
    draftSyncs.set(threadId, initial);
    return initial;
  }
  const draftPatches: ContinuityDraftPatch[] = [];
  let chatEventRows = [...(options.chatEventRows ?? [])];

  if (options.chatEventRows !== undefined) {
    context.mocks.api(
      chatThreadEventsContract.rows,
      ({ params, query, respond }) => {
        const requestCursor =
          query.sinceEventId === undefined
            ? ({ lastEventId: null, lastSeqId: 0 } as const)
            : {
                lastEventId: query.sinceEventId,
                lastSeqId: query.sinceSeqId,
              };
        const remainingRows = chatEventRows
          .filter((row) => {
            return (
              row.chatThreadId === params.threadId &&
              row.seqId > requestCursor.lastSeqId
            );
          })
          .sort((left, right) => {
            return left.seqId - right.seqId;
          });
        const page = remainingRows.slice(0, query.limit);
        const lastRow = page.at(-1);
        return respond(200, {
          rows: page,
          cursor: lastRow
            ? { lastEventId: lastRow.id, lastSeqId: lastRow.seqId }
            : requestCursor,
          hasMore: page.length < remainingRows.length,
        });
      },
    );
  }

  context.mocks.api(chatThreadMetadataContract.get, ({ params, respond }) => {
    const thread = threadById.get(params.id);
    if (!thread) {
      return respond(404, {
        error: {
          code: "CHAT_THREAD_NOT_FOUND",
          message: "Chat thread not found",
        },
      });
    }
    return respond(200, {
      id: thread.id,
      title: thread.title,
      selectedModel: thread.selectedModel,
      modelSettings: thread.modelSettings ?? {},
      serviceTier: thread.serviceTier,
      pinnedAt: thread.pinnedAt,
      archived: thread.archived,
      hidden: thread.hidden,
      muted: thread.muted ?? false,
      workspace: thread.workspace ?? null,
      computerUseHostId: null,
      cloudBrowserEnabled: true,
    });
  });
  context.mocks.api(
    chatThreadDraftContract.get,
    async ({ params, respond }) => {
      await options.beforeDraftResponse?.(params.id);
      const stored = drafts.get(params.id) ?? {
        draftUserMessage: null,
        draftAttachments: null,
      };
      return respond(200, {
        ...stored,
        sync: stored.sync ?? syncForThread(params.id),
      });
    },
  );
  context.mocks.api(
    chatThreadDraftContract.sync,
    ({ body, params, respond }) => {
      const patch: ContinuityDraftPatch = {
        threadId: params.id,
        draftUserMessage: body.draftUserMessage,
        draftAttachments: body.draftAttachments ?? null,
      };
      draftPatches.push(patch);
      const current = syncForThread(params.id);
      const reset = body.sent === true;
      const revision = Math.max(current.revision, body.sync?.revision ?? 0) + 1;
      const next = {
        epoch: reset ? current.epoch + 1 : current.epoch,
        revision,
        ydoc: reset ? "AAA=" : `rev-${revision}`,
        signature: String(revision).padStart(64, "0"),
      };
      draftSyncs.set(params.id, next);
      drafts.set(params.id, {
        ...readStoredDraftMessage(patch.draftUserMessage),
        draftAttachments: patch.draftAttachments,
        sync: next,
      });
      return respond(200, { sync: next, refresh: false });
    },
  );
  context.mocks.api(
    chatThreadByIdContract.patch,
    ({ body, params, respond }) => {
      const patch: ContinuityDraftPatch = {
        threadId: params.id,
        draftUserMessage: body.draftUserMessage,
        draftAttachments: body.draftAttachments ?? null,
      };
      draftPatches.push(patch);
      drafts.set(params.id, {
        ...readStoredDraftMessage(patch.draftUserMessage),
        draftAttachments: patch.draftAttachments,
      });
      return respond(204);
    },
  );
  context.mocks.api(webFilesContract.fileUrl, async ({ query, respond }) => {
    const resolution =
      (await options.resolveAttachment?.(query.file_id)) ?? "available";
    if (resolution === "missing") {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "File not found" },
      });
    }
    return respond(200, {
      downloadUrl: new URL(
        "?download=1",
        `https://download.vm7.io/chat-continuity/${query.file_id}`,
      ).href,
      url: `https://download.vm7.io/chat-continuity/${query.file_id}`,
      expiresAt: "2099-01-01T00:00:00.000Z",
      publicUrl: `https://cdn.vm7.io/artifacts/tests/chat-continuity/${query.file_id}`,
    });
  });

  return {
    pageOptions: {
      auth,
      cachedChatThreadEvents: cachedChatListEvents(
        options.caseId,
        options.threads,
      ),
    },
    draftPatches,
    setChatEventRows(rows) {
      chatEventRows = [...rows];
    },
  };
}

export function continuitySidebarLink(threadId: string): HTMLAnchorElement {
  const activeThreadList = document.querySelector<HTMLElement>(
    '[data-testid="chat-list-column"]',
  );
  if (!activeThreadList) {
    throw new Error("Expected an active chat thread list");
  }
  const link = sidebarThreadLinks().find((candidate) => {
    return (
      candidate.isConnected &&
      activeThreadList.contains(candidate) &&
      candidate.dataset.sidebarChatThreadId === threadId
    );
  });
  if (!link) {
    throw new Error(`Expected sidebar link for ${threadId}`);
  }
  return link;
}
