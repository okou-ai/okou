import { artifactSnapshot } from "../artifact-snapshot.ts";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { chatRelationsContract } from "@okouai/api-contracts/contracts/chat-relations";
import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  chatSearchContract,
  chatThreadsContract,
  chatThreadByIdContract,
  chatThreadMetadataContract,
  chatThreadDraftContract,
  chatThreadMarkAllReadContract,
  chatThreadMarkReadContract,
  chatThreadModelSelectionContract,
  chatThreadEventsContract,
  chatThreadUsageContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { mockApi } from "../msw-contract.ts";

export const DEFAULT_DRAFT_SYNC = {
  epoch: 0,
  revision: 0,
  ydoc: "AAA=",
  signature: "0".repeat(64),
} as const;

export function draftSyncFor(seed: unknown, revision = 1) {
  const encoded = JSON.stringify(seed);
  return {
    epoch: 0,
    revision,
    ydoc: encoded.length > 0 ? `seed:${encoded}` : "AAA=",
    signature: String(revision).padStart(64, "0"),
  };
}

export function nextDraftReceipt(
  base:
    | {
        readonly epoch: number;
        readonly revision: number;
        readonly ydoc: string;
        readonly signature: string;
      }
    | undefined,
  sent: boolean | "ifUnchanged" | "replaceIfUnchanged" | undefined,
) {
  const current = base ?? DEFAULT_DRAFT_SYNC;
  const reset = sent === true || sent === "ifUnchanged";
  const revision = current.revision + 1;
  return {
    sync: {
      epoch: reset ? current.epoch + 1 : current.epoch,
      revision,
      ydoc: reset ? "AAA=" : `rev-${revision}`,
      signature: String(revision).padStart(64, "0"),
    },
    refresh: false,
  };
}

export const chatThreadHandlers = [
  mockApi(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  }),
  // GET /api/chat-drafts/composer
  mockApi(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: null,
      draftAttachments: null,
      sync: DEFAULT_DRAFT_SYNC,
    });
  }),

  // PUT /api/chat-drafts/composer
  mockApi(composerDraftContract.sync, ({ body, respond }) => {
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  }),

  // PATCH /api/chat-drafts/composer
  mockApi(composerDraftContract.patch, ({ respond }) => {
    return respond(204);
  }),

  // GET /api/chat-threads/snapshot
  mockApi(chatThreadsContract.snapshot, ({ respond }) => {
    return respond(200, {
      chatThreads: [],
      latestEventId: null,
      latestSeqId: null,
    });
  }),

  // GET /api/chat-threads/events
  mockApi(chatThreadsContract.events, ({ respond }) => {
    return respond(200, {
      events: [],
      hasMore: false,
    });
  }),

  // GET /api/chat/search
  mockApi(chatSearchContract.search, ({ respond }) => {
    return respond(200, { results: [] });
  }),

  // GET /api/indicators
  mockApi(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, { threads: {}, unreadAt: {} });
  }),

  // POST /api/chat-threads (create new thread)
  mockApi(chatThreadsContract.create, ({ body, respond }) => {
    return respond(201, {
      id: body.clientThreadId ?? "b0000000-0000-4000-a000-000000000001",
      title: null,
      createdAt: "2026-03-10T00:00:00Z",
      selectedModel: body.model === undefined ? "claude-sonnet-5" : body.model,
      serviceTier: body.serviceTier ?? null,
    });
  }),

  mockApi(chatThreadUsageContract.read, ({ respond }) =>
    respond(200, { runs: [] }),
  ),

  // POST /api/chat/events/catch-up
  mockApi(chatThreadEventsContract.catchUp, ({ body, respond }) => {
    return respond(200, {
      events: Object.fromEntries(
        body.map(([threadId]) => {
          return [threadId, []];
        }),
      ),
      notFoundThreads: [],
    });
  }),

  // GET /api/chat-threads/:threadId/event-snapshot
  mockApi(chatThreadEventsContract.snapshot, ({ respond }) => {
    return respond(404, {
      error: {
        message: "Chat event snapshot not found",
        code: "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
      },
    });
  }),

  // GET /api/chat-threads/:threadId/event-rows
  mockApi(chatThreadEventsContract.rows, ({ respond }) => {
    return respond(200, {
      rows: [],
      cursor: { lastEventId: null, lastSeqId: 0 },
      hasMore: false,
    });
  }),

  mockApi(artifactSyncContract.read, ({ respond }) => {
    return respond(200, artifactSnapshot([]));
  }),

  mockApi(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [], invitations: [] });
  }),

  mockApi(artifactDownloadsContract.publicFiles, ({ respond }) =>
    respond(404, {
      error: { code: "NOT_FOUND", message: "No public publication" },
    }),
  ),

  // A message URL can have a content reader without a managed catalog entry.
  mockApi(artifactReferencesContract.byUrl, ({ respond }) =>
    respond(404, {
      error: { code: "NOT_FOUND", message: "Artifact not found" },
    }),
  ),

  mockApi(chatRelationsContract.children, ({ respond }) => {
    return respond(200, { items: [] });
  }),

  mockApi(chatRelationsContract.communications, ({ respond }) => {
    return respond(200, { items: [] });
  }),

  // POST /api/chat-threads/:id/followup: no follow-up unless a test supplies one.
  mockApi(chatThreadFollowupContract.suggest, ({ body, respond }) => {
    return respond(200, {
      userEventId: body.userEventId,
      followup: null,
      status: "ineligible",
    });
  }),

  // GET /api/chat-threads/:id/metadata
  mockApi(chatThreadMetadataContract.get, ({ respond }) => {
    return respond(404, {
      error: {
        code: "CHAT_THREAD_NOT_FOUND",
        message: "Chat thread not found",
      },
    });
  }),

  // GET /api/chat-threads/:id/draft
  mockApi(chatThreadDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: null,
      draftAttachments: null,
      sync: DEFAULT_DRAFT_SYNC,
    });
  }),

  // PUT /api/chat-threads/:id/draft
  mockApi(chatThreadDraftContract.sync, ({ body, respond }) => {
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  }),

  // PATCH /api/chat-threads/:id (update draft)
  mockApi(chatThreadByIdContract.patch, ({ respond }) => {
    return respond(204);
  }),

  // POST /api/chat-threads/:id/model-selection
  mockApi(chatThreadModelSelectionContract.update, ({ respond }) => {
    return respond(204);
  }),

  mockApi(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(409, {
      error: {
        code: "HOST_OFFLINE",
        message: "The computer is offline",
      },
    });
  }),

  // POST /api/chat-thread-unreads/mark-read
  mockApi(chatThreadMarkAllReadContract.markAllRead, ({ respond }) => {
    return respond(204);
  }),

  // POST /api/chat-threads/:id/mark-read
  mockApi(chatThreadMarkReadContract.markRead, ({ respond }) => {
    return respond(200, { lastReadAt: null });
  }),
];
