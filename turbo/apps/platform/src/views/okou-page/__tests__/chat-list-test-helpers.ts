import { installConnectedPersonalSubscriptions } from "./personal-subscription-fixtures.ts";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import {
  chatThreadEventsContract,
  chatThreadMetadataContract,
  chatThreadsContract,
  chatThreadEventSchema,
  type ChatThreadEvent,
  type ChatThreadSnapshotProjection,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  computerUseHostsContract,
  type ComputerUseHost,
} from "@okouai/api-contracts/contracts/computer-use";
import { remotesContract } from "@okouai/api-contracts/contracts/remotes";
import type { AvailableRunModel } from "@okouai/api-contracts/contracts/model-providers";

import {
  queryAllByRoleFast,
  type SetupPageAuth,
} from "../../../__tests__/page-helper.ts";
import { mockSubscriptionRunModel } from "../../../mocks/handlers/api-run-models.ts";
import type { ChatThreadEventQueryResult } from "../../../signals/chat-database/types.ts";
import {
  mockChatThreadSnapshotResponse,
  type TestContext,
} from "../../../signals/__tests__/test-helpers.ts";

export function chatListThreadId(index: number): string {
  return `b7000000-0000-4000-a000-${index.toString().padStart(12, "0")}`;
}

function chatListEventId(caseId: number, sequence: number): string {
  const suffix = caseId * 1000 + sequence;
  return `d7000000-0000-4000-a000-${suffix.toString().padStart(12, "0")}`;
}

export function chatListAuth(caseId: number): Exclude<SetupPageAuth, null> {
  const userId = `chat-list-user-${caseId}`;
  const orgId = `chat-list-org-${caseId}`;
  return {
    user: { id: userId, fullName: "Chat list user" },
    organization: {
      activeOrg: { id: orgId, name: "Chat list org" },
      memberships: [{ id: orgId }],
    },
  };
}

export function chatListThread(
  index: number,
  title: string,
  overrides: Partial<ChatThreadSnapshotProjection> = {},
): ChatThreadSnapshotProjection {
  const timestamp = new Date(Date.UTC(2026, 7, 1, 0, index)).toISOString();
  return {
    id: chatListThreadId(index),
    title,
    sortAt: timestamp,
    createdAt: timestamp,
    updatedAt: timestamp,
    pinnedAt: null,
    archived: false,
    renamedAt: null,
    selectedModel: "claude-sonnet-5",
    serviceTier: null,
    computerUseHostId: null,
    cloudBrowserEnabled: false,
    ...overrides,
  };
}

export function chatListEvent(
  caseId: number,
  sequence: number,
  kind: ChatThreadEvent["kind"],
  threadId: string,
  overrides: Partial<ChatThreadEvent> = {},
): ChatThreadEvent {
  const seconds = sequence.toString().padStart(2, "0");
  return chatThreadEventSchema.parse({
    id: chatListEventId(caseId, sequence),
    seqId: sequence,
    kind,
    chatThreadId: threadId,
    title: null,
    selectedModel: null,
    serviceTier: null,
    computerUseHostId: null,
    cloudBrowserEnabled: false,
    createdAt: `2026-08-01T01:00:${seconds}.000Z`,
    ...overrides,
  });
}

export function cachedChatListEvents(
  caseId: number,
  chatThreads: readonly ChatThreadSnapshotProjection[],
  events: readonly ChatThreadEvent[] = [],
): ChatThreadEventQueryResult {
  return {
    snapshot: {
      chatThreads: [...chatThreads],
      latestEventId: chatListEventId(caseId, 1),
      latestSeqId: 1,
    },
    events: [...events],
  };
}

/** The next event crosses the list's 100-event snapshot refresh threshold. */
export function cachedChatListAtRefreshThreshold(
  caseId: number,
  thread: ChatThreadSnapshotProjection,
) {
  const history = Array.from({ length: 100 }, (_, index) => {
    return chatListEvent(caseId, index + 2, "sort_touched", thread.id, {
      createdAt: new Date(
        Date.parse(thread.createdAt) + index * 1000,
      ).toISOString(),
    });
  });
  return cachedChatListEvents(caseId, [thread], history);
}

interface ChatListStreamOptions {
  readonly caseId: number;
  readonly snapshot: readonly ChatThreadSnapshotProjection[];
  readonly events?: readonly ChatThreadEvent[];
  readonly remoteGate?: Promise<void>;
  readonly onRemoteRead?: () => void;
}

export function installChatListStream(
  context: TestContext,
  options: ChatListStreamOptions,
): {
  readonly setEvents: (events: readonly ChatThreadEvent[]) => void;
} {
  let currentEvents = [...(options.events ?? [])];
  context.mocks.api(chatThreadsContract.snapshot, async ({ respond }) => {
    options.onRemoteRead?.();
    await options.remoteGate;
    return respond(
      200,
      mockChatThreadSnapshotResponse(context, {
        chatThreads: [...options.snapshot],
        latestEventId: chatListEventId(options.caseId, 1),
        latestSeqId: 1,
      }),
    );
  });
  context.mocks.api(chatThreadsContract.events, async ({ query, respond }) => {
    options.onRemoteRead?.();
    await options.remoteGate;
    const sinceSeqId = query.sinceSeqId ?? 0;
    const events = currentEvents.filter((event) => {
      return event.seqId > sinceSeqId;
    });
    return respond(200, {
      events,
      hasMore: false,
    });
  });
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, { threads: {}, unreadAt: {} });
  });
  context.mocks.api(computerUseHostsContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Computer-use host not found" },
    });
  });
  return {
    setEvents(events) {
      currentEvents = [...events];
    },
  };
}

export function installChatListRunModels(context: TestContext): void {
  installConnectedPersonalSubscriptions(context);
  const modelEntries = [
    ["claude-sonnet-5", "Claude Sonnet 5"],
    ["gpt-6-sol", "GPT 6 Sol"],
    ["gpt-5.6-sol", "GPT 5.6 Sol"],
    ["gpt-5.6-luna", "GPT 5.6 Luna"],
  ] as const;
  const models: AvailableRunModel[] = modelEntries.map(
    ([model, modelLabel]) => {
      return mockSubscriptionRunModel(model, { modelLabel });
    },
  );
  context.mocks.data.availableRunModels(models);
}

interface ActiveChatBoundaryOptions {
  readonly metadata?: ChatThreadSnapshotProjection;
  readonly hosts?: readonly ComputerUseHost[];
}

export function installActiveChatBoundaries(
  context: TestContext,
  options: ActiveChatBoundaryOptions = {},
): void {
  context.mocks.api(chatThreadMetadataContract.get, ({ respond }) => {
    const thread = options.metadata;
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
      selectedModel: thread.selectedModel ?? null,
      modelSettings: thread.modelSettings ?? {},
      serviceTier: thread.serviceTier ?? null,
      pinnedAt: thread.pinnedAt,
      archived: thread.archived,
      muted: thread.muted ?? false,
      workspace: thread.workspace ?? null,
      computerUseHostId: thread.computerUseHostId ?? null,
      cloudBrowserEnabled: thread.cloudBrowserEnabled ?? false,
    });
  });
  context.mocks.api(browserContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Browser session not found" },
    });
  });
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    const host = options.hosts?.find((candidate) => {
      return candidate.id === params.hostId;
    });
    return host
      ? respond(200, host)
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Computer-use host not found" },
        });
  });
  context.mocks.api(remotesContract.overview, ({ respond }) => {
    return respond(200, {
      cloudBrowserAvailable: true,
      sshHosts: [],
      vncHosts: [],
      computerUseHosts: (options.hosts ?? []).map((host) => {
        return {
          id: host.id,
          hostName: host.hostName ?? host.displayName,
          displayName: host.displayName,
          lastSeenAt: host.lastSeenAt,
          status: host.status,
        };
      }),
      cloudBrowserEnabledByDefault: true,
    });
  });
  context.mocks.api(chatThreadEventsContract.snapshot, ({ respond }) => {
    return respond(404, {
      error: {
        code: "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
        message: "Chat event snapshot not found",
      },
    });
  });
  context.mocks.api(chatThreadEventsContract.rows, ({ query, respond }) => {
    return respond(200, {
      rows: [],
      cursor:
        query.sinceEventId === undefined
          ? { lastEventId: null, lastSeqId: 0 }
          : {
              lastEventId: query.sinceEventId,
              lastSeqId: query.sinceSeqId,
            },
      hasMore: false,
    });
  });
}

export function sidebarThreadLinks(): HTMLAnchorElement[] {
  const chatListColumn = document.querySelector<HTMLElement>(
    '[data-testid="chat-list-column"]',
  );
  if (!chatListColumn) {
    return [];
  }
  return queryAllByRoleFast("link", chatListColumn).filter(
    (candidate): candidate is HTMLAnchorElement => {
      return Object.hasOwn(candidate.dataset, "sidebarChatThreadId");
    },
  );
}

export function sidebarThreadTitles(): string[] {
  return sidebarThreadLinks().map((link) => {
    return (
      link
        .querySelector('[data-slot="sidebar-thread-title"]')
        ?.textContent?.replace(/\s+/gu, " ")
        .trim() ?? ""
    );
  });
}

export function fastButton(
  name: string,
  container: ParentNode = document,
): HTMLElement {
  const button = queryAllByRoleFast("button", container).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.replace(/\s+/gu, " ").trim() === name
    );
  });
  if (!button) {
    throw new Error(`Expected button ${name}`);
  }
  return button;
}
