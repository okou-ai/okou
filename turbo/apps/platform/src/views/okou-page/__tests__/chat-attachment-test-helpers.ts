import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { draftSyncFor } from "../../../mocks/handlers/api-chat-threads.ts";
import type { MessageArtifactDetail } from "@okouai/api-contracts/contracts/message-artifact";
import type { infer as zInfer } from "zod";
import type { composerDraftSchema } from "@okouai/api-contracts/validators/chat-threads";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import {
  chatThreadDraftContract,
  chatThreadEventsContract,
  chatThreadsContract,
  type ChatThreadArtifactFile,
  type PersistedAttachment,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { waitFor } from "@testing-library/react";

import { queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import {
  mockChatThreadSnapshotResponse,
  chatEventRowsResponse,
  type TestContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import { mockChatLifecycle, threadListSnapshot } from "./chat-test-helpers.ts";

type ChatThreadDraft = zInfer<typeof composerDraftSchema>;

type MockChatLifecycleOptions = NonNullable<
  Parameters<typeof mockChatLifecycle>[1]
>;

export const ATTACHMENT_THREAD_ID = "b0000000-0000-4000-a000-000000000081";
export const SECOND_ATTACHMENT_THREAD_ID =
  "b0000000-0000-4000-a000-000000000082";
export const ATTACHMENT_RUN_ID = "d0000000-0000-4000-a000-000000000081";

export type AttachmentChatEvent = NonNullable<
  MockChatLifecycleOptions["chatEvents"]
>[number];

export function publicArtifactUrl(filename: string): string {
  return `https://cdn.vm7.io/artifacts/tests/chat-attachments/${filename}`;
}

export function privateAttachmentUrl(fileId: string): string {
  return `http://localhost/api/web/file-url?file_id=${encodeURIComponent(fileId)}`;
}

export function artifactFile(
  filename: string,
  overrides: Partial<ChatThreadArtifactFile> = {},
): ChatThreadArtifactFile {
  return {
    id: crypto.randomUUID(),
    filename,
    contentType: "application/octet-stream",
    size: 1024,
    url: publicArtifactUrl(filename),
    createdAt: "2026-03-10T00:00:01Z",
    googleDriveSync: { status: "not_synced" },
    ...overrides,
  };
}

export function mockMessageArtifactDetails(
  context: TestContext,
  files: (
    url: string,
  ) =>
    | readonly ChatThreadArtifactFile[]
    | Promise<readonly ChatThreadArtifactFile[]>,
) {
  const publications = new Map<string, ChatThreadArtifactFile>();
  context.mocks.api(
    artifactReferencesContract.driveStatus,
    ({ params, respond }) => {
      const file = publications.get(params.publicationId);
      return file?.googleDriveSync
        ? respond(200, {
            googleDriveConnectionId: file.googleDriveConnectionId,
            googleDriveSync: file.googleDriveSync,
          })
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Missing status" },
          });
    },
  );
  context.mocks.api(
    artifactReferencesContract.byUrl,
    async ({ query, respond }) => {
      const candidates = await files(query.url);
      // The file endpoint identifies an upload by ID, regardless of filename hints.
      const lookup = new URL(query.url, location.origin);
      const fileId =
        lookup.pathname === "/api/web/file-url" &&
        (lookup.origin === location.origin ||
          lookup.origin === "https://api.okou.ai")
          ? lookup.searchParams.get("file_id")
          : null;
      const match = (url: string) => {
        return (
          new URL(url, location.origin).href.replace(/\/$/, "") ===
          new URL(query.url, location.origin).href.replace(/\/$/, "")
        );
      };
      const file = candidates.find((item) => {
        return (
          item.id === fileId ||
          match(item.url) ||
          (item.aliasUrl && match(item.aliasUrl))
        );
      });
      if (!file) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown artifact" },
        });
      }
      const publicationId = file.artifactId ?? crypto.randomUUID();
      publications.set(publicationId, file);
      let preview: MessageArtifactDetail["preview"];
      if (file.artifactKind) {
        preview = {
          kind:
            file.artifactKind === "hosted-site"
              ? "website"
              : "presentation-html",
          pageUrl: file.url,
          aliasUrl: file.aliasUrl,
        };
      } else if (file.contentType.startsWith("image/")) {
        preview = { kind: "image", imageUrl: file.url };
      } else if (file.contentType.startsWith("video/")) {
        preview = { kind: "video", playbackUrl: file.url };
      } else if (file.contentType.startsWith("audio/")) {
        preview = { kind: "audio", playbackUrl: file.url };
      } else if (file.contentType === "text/html") {
        preview = { kind: "html", pageUrl: file.url };
      } else {
        preview = {
          kind:
            file.contentType === "text/markdown"
              ? "markdown"
              : file.contentType === "application/pdf"
                ? "pdf"
                : "file",
          fileUrl: file.url,
        };
      }
      return respond(200, {
        url: file.url,
        filename: file.filename,
        contentType: file.contentType,
        size: file.size,
        preview,
        owner: {
          publicationId,
          fileId: file.id,
          createdAt: file.createdAt,
          title: file.title,
          artifactId: file.artifactId,
        },
      });
    },
  );
}

export function draftAttachment(
  filename: string,
  overrides: Partial<PersistedAttachment> = {},
): PersistedAttachment {
  return {
    id: `draft-${filename}`,
    filename,
    contentType: "image/png",
    size: 1024,
    url: publicArtifactUrl(filename),
    ...overrides,
  };
}

export function draftForAttachment(
  attachment: PersistedAttachment,
  text = "Draft message",
): ChatThreadDraft {
  const filePart = {
    type: "file" as const,
    fileId: attachment.id,
    filenameSnapshot: attachment.filename,
    contentType: attachment.contentType,
  };
  return {
    draftUserMessage: {
      version: 1,
      parts: text ? [filePart, { type: "text", text }] : [filePart],
    },
    draftAttachments: [attachment],
  };
}

type MockAttachmentChatOptions = {
  readonly threadId?: string;
  readonly chatEvents?: AttachmentChatEvent[];
  readonly draft?: ChatThreadDraft;
  readonly artifacts?: readonly ChatThreadArtifactFile[];
  readonly artifactRunId?: string;
  readonly threadTitle?: string;
  readonly onSendRequest?: MockChatLifecycleOptions["onSendRequest"];
};

export function mockAttachmentChat(
  context: TestContext,
  options: MockAttachmentChatOptions = {},
): void {
  const threadId = options.threadId ?? ATTACHMENT_THREAD_ID;
  mockChatLifecycle(context, {
    threadId,
    threadTitle: options.threadTitle ?? "Attachment chat",
    chatEvents: options.chatEvents ?? [],
    onSendRequest: options.onSendRequest,
  });
  context.mocks.api(browserContract.get, ({ respond }) => {
    return respond(404, {
      error: {
        code: "BROWSER_NOT_FOUND",
        message: "Managed browser not found",
      },
    });
  });
  mockMessageArtifactDetails(context, () => {
    return options.artifacts ?? [];
  });
  if (options.draft) {
    const draft = options.draft;
    context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
      return respond(200, {
        ...draft,
        sync: draft.sync ?? draftSyncFor(draft),
      });
    });
  }
}

export function mockPrivateUrlSequence(
  context: TestContext,
  urlsByFileId: Readonly<Record<string, readonly string[]>>,
  publicUrlsByFileId: Readonly<Record<string, string>> = {},
): void {
  const calls = new Map<string, number>();
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const urls = urlsByFileId[query.file_id];
    if (!urls || urls.length === 0) {
      return respond(404, {
        error: { code: "FILE_NOT_FOUND", message: "File not found" },
      });
    }
    const call = calls.get(query.file_id) ?? 0;
    calls.set(query.file_id, call + 1);
    return respond(200, {
      downloadUrl: new URL(
        "?download=1",
        urls[Math.min(call, urls.length - 1)]!,
      ).href,
      url: urls[Math.min(call, urls.length - 1)]!,
      expiresAt: "2099-01-01T00:00:00.000Z",
      publicUrl:
        publicUrlsByFileId[query.file_id] ?? publicArtifactUrl(query.file_id),
    });
  });
}

type SplitAttachmentChat = {
  readonly threadId: string;
  readonly events: AttachmentChatEvent[];
  readonly artifacts?: readonly ChatThreadArtifactFile[];
  readonly title: string;
};

export function mockSplitAttachmentChats(
  context: TestContext,
  left: SplitAttachmentChat,
  right: SplitAttachmentChat,
  onSendRequest?: MockChatLifecycleOptions["onSendRequest"],
): void {
  mockAttachmentChat(context, {
    threadId: left.threadId,
    chatEvents: left.events,
    artifacts: left.artifacts,
    threadTitle: left.title,
    onSendRequest,
  });
  const chats = new Map(
    [left, right].map((chat) => {
      return [chat.threadId, chat] as const;
    }),
  );
  context.mocks.api(chatThreadsContract.snapshot, ({ respond }) => {
    return respond(
      200,
      mockChatThreadSnapshotResponse(context, {
        chatThreads: threadListSnapshot(
          [left, right].map((chat) => {
            return {
              id: chat.threadId,
              title: chat.title,

              createdAt: "2026-03-10T00:00:00Z",
              updatedAt: "2026-03-10T00:00:00Z",
            };
          }),
        ),
        latestEventId: null,
        latestSeqId: null,
      }),
    );
  });
  context.mocks.api(
    chatThreadEventsContract.rows,
    ({ params, query, respond }) => {
      const chat = chats.get(params.threadId);
      if (!chat) {
        return respond(404, {
          error: { code: "THREAD_NOT_FOUND", message: "Thread not found" },
        });
      }
      const rows = mockChatEventRows(
        normalizeMockChatEvents(chat.events, params.threadId),
      )
        .filter((row) => {
          return row.seqId > query.sinceSeqId;
        })
        .slice(0, query.limit ?? 50);
      return respond(200, chatEventRowsResponse(rows, query));
    },
  );
  mockMessageArtifactDetails(context, () => {
    return [...(left.artifacts ?? []), ...(right.artifacts ?? [])];
  });
}

export function userMessage(
  parts: UserMessageDocument["parts"],
): UserMessageDocument {
  return { version: 1, parts };
}

export function getNamedButton(
  name: string,
  container: ParentNode = document.body,
): HTMLElement {
  const button = queryAllByRoleFast("button", container).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!button) {
    throw new Error(`Expected button named "${name}"`);
  }
  return button;
}

export function queryNamedButton(
  name: string,
  container: ParentNode = document.body,
): HTMLElement | null {
  return (
    queryAllByRoleFast("button", container).find((candidate) => {
      return (
        candidate.getAttribute("aria-label") === name ||
        candidate.textContent?.trim() === name
      );
    }) ?? null
  );
}

export function getNamedLink(
  name: string,
  container: ParentNode = document.body,
): HTMLElement {
  const links = queryAllByRoleFast("link", container);
  const link = links.find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!link) {
    const available = links.map((candidate) => {
      return candidate.getAttribute("aria-label") ?? candidate.textContent;
    });
    throw new Error(
      `Expected link named "${name}"; available links: ${JSON.stringify(available)}`,
    );
  }
  return link;
}

export function findNamedButton(
  name: string,
  container: ParentNode = document.body,
): Promise<HTMLElement> {
  return waitFor(() => {
    return getNamedButton(name, container);
  });
}

export function findNamedLink(
  name: string,
  container: ParentNode = document.body,
): Promise<HTMLElement> {
  return waitFor(() => {
    return getNamedLink(name, container);
  });
}

function getNamedMenuItem(
  name: string,
  container: ParentNode = document.body,
): HTMLElement {
  const menuItem = [
    ...queryAllByRoleFast("menuitem", container),
    ...queryAllByRoleFast("menuitemradio", container),
  ].find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!menuItem) {
    throw new Error(`Expected menu item named "${name}"`);
  }
  return menuItem;
}

export function findNamedMenuItem(
  name: string,
  container: ParentNode = document.body,
): Promise<HTMLElement> {
  return waitFor(() => {
    return getNamedMenuItem(name, container);
  });
}
