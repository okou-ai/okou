import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { chatRelationsContract } from "@okouai/api-contracts/contracts/chat-relations";
import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import {
  chatSearchContract,
  chatThreadsContract,
  chatThreadByIdContract,
  chatThreadMetadataContract,
  chatThreadDraftContract,
  chatThreadMarkAllReadContract,
  chatThreadMarkReadContract,
  chatThreadComputerUseHostContract,
  chatThreadWorkspaceContract,
  chatThreadModelSelectionContract,
  chatThreadEventsContract,
  chatThreadUsageContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { workspacesContract } from "@okouai/api-contracts/contracts/workspaces";
import { mockApi } from "../msw-contract.ts";

export const chatThreadHandlers = [
  // GET /api/chat-drafts/composer
  mockApi(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: null,
      draftAttachments: null,
    });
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

  // GET /api/chat-thread-drafts
  mockApi(chatThreadsContract.drafts, ({ respond }) => {
    return respond(200, { draftThreadIds: [] });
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

  // Canonical directory list, including thread-scoped resource panels.
  mockApi(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  }),

  mockApi(artifactFavoritesContract.status, ({ query, respond }) => {
    return respond(200, {
      favorites: Object.fromEntries(
        query.artifactIds.split(",").map((id) => [id, false]),
      ),
    });
  }),

  mockApi(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [] });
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
    });
  }),

  // PATCH /api/chat-threads/:id (update draft)
  mockApi(chatThreadByIdContract.patch, ({ respond }) => {
    return respond(204);
  }),

  // POST /api/chat-threads/:id/model-selection
  mockApi(chatThreadModelSelectionContract.update, ({ respond }) => {
    return respond(204);
  }),

  // POST /api/chat-threads/:id/computer-use-host
  mockApi(chatThreadComputerUseHostContract.update, ({ respond }) => {
    return respond(204);
  }),

  // GET /api/workspaces
  mockApi(workspacesContract.list, ({ respond }) => {
    return respond(200, { workspaces: [] });
  }),

  // GET /api/workspaces/local-connections
  mockApi(workspacesContract.localConnections, ({ respond }) => {
    return respond(200, { connections: [] });
  }),

  // POST /api/workspaces
  mockApi(workspacesContract.upsert, ({ body, respond }) => {
    const now = "2026-12-09T00:00:00.000Z";
    const segments = body.path.replace(/\/+$/, "").split("/").filter(Boolean);
    return respond(200, {
      workspace: {
        id: "w0000000-0000-4000-a000-000000000001",
        connectionId: body.connectionId,
        path: body.path,
        name: body.name ?? segments[segments.length - 1] ?? body.path,
        skillsRevision: 0,
        skillsCount: 0,
        lastUsedAt: now,
        archivedAt: null,
      },
    });
  }),

  // GET /api/workspaces/:id/skills
  mockApi(workspacesContract.skills, ({ params, respond }) => {
    return respond(200, {
      workspaceId: params.id,
      revision: "0:0",
      skills: [],
    });
  }),

  // GET /api/chat-threads/recent-workspaces
  mockApi(chatThreadWorkspaceContract.recent, ({ respond }) => {
    return respond(200, { workspaces: [] });
  }),

  // GET /api/chat-threads/:id/workspace
  mockApi(chatThreadWorkspaceContract.get, ({ respond }) => {
    return respond(200, { workspace: null });
  }),

  // PUT /api/chat-threads/:id/workspace
  mockApi(chatThreadWorkspaceContract.update, ({ body, respond }) => {
    return respond(200, { workspace: body.workspace });
  }),

  // POST /api/chat-threads/workspaces/directories/pipe
  mockApi(chatThreadWorkspaceContract.createDirectoryPipe, ({ respond }) => {
    return respond(200, {
      mode: "pipe",
      pipeId: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
      sub: "org_mock:user_mock",
      port: 1,
      exp: 1_900_000_000,
      clientSig: "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
      relayUrl: "wss://pipe.okou.site",
    });
  }),

  // POST /api/chat-threads/workspaces/directories/pipe/wake
  mockApi(chatThreadWorkspaceContract.wakeDirectoryPipe, ({ respond }) => {
    return respond(200, { ok: true });
  }),

  // POST /api/node-tunnel/tickets — mocked hosts predate the node tunnel by
  // default, and the `nodeTunnel` switch is off, so the App only asks when a
  // test enables the switch; such tests override this to exercise the tunnel.
  mockApi(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(409, {
      error: {
        code: "NODE_TUNNEL_UNSUPPORTED",
        message: "This computer does not support the node tunnel yet",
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
