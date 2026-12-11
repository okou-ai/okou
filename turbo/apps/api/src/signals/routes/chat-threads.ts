import { chatThreadEventRows } from "../services/chat-event-row-read.service";
import { chatThreadUsageRoutes } from "./chat-threads-usage";
import { chatThreadEstimatesRoutes } from "./chat-threads-estimates";
import { chatRelationsRoutes } from "./chat-relations";
import { chatThreadActivitySummaryRoutes } from "./chat-threads-activity-summary";
import { chatThreadFollowupRoutes } from "./chat-threads-followup";
import { chatInputStatusRoutes } from "./chat-input-status";
import { chatThreadDetailTransforms } from "@okouai/api-contracts/client-transforms/chat-thread-detail";
import { command, computed } from "ccstate";
import {
  chatSearchContract,
  chatThreadByIdContract,
  chatThreadArtifactsContract,
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { uuid } from "zod";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { generatePresignedGetUrl } from "../external/s3";
import { notFound } from "../../lib/error";
import { env } from "../../lib/env";
import { PRESIGNED_URL_TTL_SECONDS } from "../../lib/presigned-urls";
import {
  chatIndicators,
  chatThreadDraftIds,
} from "../services/chat-thread.service";
import { chatThreadReadState } from "../services/chat-thread-read-state-query";
import { chatSearch } from "../services/chat-search.service";
import {
  catchUpChatThreadEvents,
  chatThreadEventSnapshot,
} from "../services/chat-event-snapshot.service";
import {
  getChatThreadEventsSince,
  getChatThreadSnapshot,
} from "../services/chat-thread-event.service";
import { isOwnedChatThreadSnapshotObjectKey } from "../services/chat-thread-snapshot-object";
import type { RouteEntry } from "../route-entry";
import { chatThreadsArtifactsSyncRoutes } from "./chat-threads-artifacts-sync";
import { chatThreadComputerUseHostRoutes } from "./chat-threads-computer-use-host";
import { chatThreadConnectorSelectionRoutes } from "./chat-threads-connector-selections";
import { chatThreadWorkspaceRoutes } from "./chat-threads-workspace";
import { chatThreadCreateRoutes } from "./chat-threads-create";
import { chatThreadDeleteRoutes } from "./chat-threads-delete";
import { chatThreadDraftGetRoutes } from "./chat-threads-draft-get";
import { chatThreadGetRoutes } from "./chat-threads-get";
import { chatThreadMarkAllReadRoutes } from "./chat-threads-mark-all-read";
import { chatThreadMarkReadRoutes } from "./chat-threads-mark-read";
import { chatThreadMarkUnreadRoutes } from "./chat-threads-mark-unread";
import { chatThreadModelSelectionRoutes } from "./chat-threads-model-selection";
import { chatThreadPatchRoutes } from "./chat-threads-patch";
import { chatThreadPinRoutes } from "./chat-threads-pin";
import { chatThreadPinOrderRoutes } from "./chat-threads-pin-order";
import { chatThreadRenameRoutes } from "./chat-threads-rename";
import { chatThreadUnpinRoutes } from "./chat-threads-unpin";
import { chatThreadArchiveAndMuteRoutes } from "./chat-threads-archive-and-mute";
import { chatResponseFeedbackRoutes } from "./chat-response-feedback";

const chatThreadIdSchema = uuid();
const catchUpChatEventsBody$ = bodyResultOf(chatThreadEventsContract.catchUp);

function chatThreadNotFound() {
  return notFound("Chat thread not found");
}

function isValidChatThreadId(id: string): boolean {
  return chatThreadIdSchema.safeParse(id).success;
}

const getChatThreadInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadByIdContract.get));

  if (!isValidChatThreadId(params.id)) {
    return chatThreadNotFound();
  }

  const thread = await get(
    chatThreadReadState({
      threadId: params.id,
      userId: auth.userId,
      orgId: auth.orgId,
    }),
  );
  if (!thread) {
    return chatThreadNotFound();
  }

  const lastReadAt = thread.lastReadAt?.toISOString() ?? null;
  return { status: 200 as const, body: { lastReadAt } };
});

const getChatThreadSnapshotInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const snapshot = await get(
    getChatThreadSnapshot({
      userId: auth.userId,
      orgId: auth.orgId,
    }),
  );

  if (!snapshot) {
    // No snapshot row is a permanent state, not a rollout fallback: every App,
    // CLI, iOS, and rollback-window API agrees on this empty shape.
    return {
      status: 200 as const,
      body: { chatThreads: [], latestEventId: null, latestSeqId: null },
    };
  }

  if (
    !isOwnedChatThreadSnapshotObjectKey(
      snapshot.objectKey,
      auth.userId,
      auth.orgId,
    )
  ) {
    throw new Error("Invalid chat thread snapshot object key");
  }

  const url = await get(
    generatePresignedGetUrl(
      env("R2_USER_STORAGES_BUCKET_NAME"),
      snapshot.objectKey,
    ),
  );
  return {
    status: 200 as const,
    body: {
      url,
      expiresInSeconds: PRESIGNED_URL_TTL_SECONDS,
      latestEventId: snapshot.latestEventId,
      latestSeqId: snapshot.latestSeqId,
    },
  };
});

const listChatThreadLifecycleEventsInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(chatThreadsContract.events));
  const result = await get(
    getChatThreadEventsSince({
      userId: auth.userId,
      orgId: auth.orgId,
      sinceSeqId: query.sinceSeqId,
    }),
  );

  if (result.kind === "expired") {
    return {
      status: 410 as const,
      body: {
        error: {
          message: "Chat thread events cursor has expired",
          code: "CHAT_THREAD_EVENTS_EXPIRED",
        },
      },
    };
  }

  return {
    status: 200 as const,
    body: {
      events: [...result.events],
      hasMore: result.hasMore,
    },
  };
});

export function createChatIndicatorsRoute(activeLimit: number): RouteEntry {
  const listChatIndicators$ = computed(async (get) => {
    const auth = get(organizationAuthContext$);
    const query = get(queryOf(chatThreadsContract.indicators));
    const indicators = await get(
      chatIndicators({
        userId: auth.userId,
        orgId: auth.orgId,
        includeActiveUnread: query.includeActiveUnread === "true",
        activeLimit,
      }),
    );

    return { status: 200 as const, body: indicators };
  });

  return {
    route: chatThreadsContract.indicators,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-thread:read",
        oauthScope: "okou:chat:read",
      },
      listChatIndicators$,
    ),
  };
}

const catchUpChatEventsInner$ = command(
  async ({ get }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await get(catchUpChatEventsBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await get(
      catchUpChatThreadEvents({
        cursors: body.data,
        userId: auth.userId,
        orgId: auth.orgId,
      }),
    );
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        events: Object.fromEntries(
          Object.entries(result.events).map(([threadId, events]) => {
            return [threadId, [...events]];
          }),
        ),
        notFoundThreads: [...result.notFoundThreads],
      },
    };
  },
);

const getChatEventSnapshotInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(chatThreadEventsContract.snapshot));
    const snapshot = await set(
      chatThreadEventSnapshot({
        threadId: params.threadId,
        userId: auth.userId,
        orgId: auth.orgId,
      }),
      signal,
    );
    if (snapshot.kind === "thread-not-found") {
      return chatThreadNotFound();
    }
    if (snapshot.kind === "snapshot-not-found") {
      return {
        status: 404 as const,
        body: {
          error: {
            message: "Chat event snapshot not found",
            code: "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
          },
        },
      };
    }

    return {
      status: 200 as const,
      body: {
        url: snapshot.url,
        expiresInSeconds: snapshot.expiresInSeconds,
        lastEventId: snapshot.lastEventId,
        lastSeqId: snapshot.lastSeqId,
      },
    };
  },
);

const listChatEventRowsInner$ = command(
  async ({ get }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(chatThreadEventsContract.rows));
    const query = get(queryOf(chatThreadEventsContract.rows));
    const page = await get(
      chatThreadEventRows({
        threadId: params.threadId,
        userId: auth.userId,
        orgId: auth.orgId,
        limit: query.limit,
        ...(query.sinceEventId === undefined
          ? { sinceSeqId: 0 as const }
          : {
              sinceSeqId: query.sinceSeqId,
              sinceEventId: query.sinceEventId,
            }),
      }),
    );
    signal.throwIfAborted();
    if (page.kind === "thread-not-found") {
      return chatThreadNotFound();
    }
    if (page.kind === "expired") {
      return {
        status: 410 as const,
        body: {
          error: {
            message: "Chat events cursor has expired",
            code: "CHAT_EVENTS_EXPIRED",
          },
        },
      };
    }

    return {
      status: 200 as const,
      body: {
        rows: [...page.rows],
        cursor: page.cursor,
        hasMore: page.hasMore,
      },
    };
  },
);

const listChatThreadDraftsInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);

  const draftThreadIds = await get(
    chatThreadDraftIds({
      orgId: auth.orgId,
      userId: auth.userId,
    }),
  );

  return {
    status: 200 as const,
    body: { draftThreadIds: [...draftThreadIds] },
  };
});

// Bounded iOS 0.73.0 App Review lock (#51517) compatibility stub: returns an
// empty inventory after checking thread ownership without reading retired tables.
const listChatThreadArtifactsInner$ = command(
  async ({ get }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(chatThreadArtifactsContract.list));
    if (!isValidChatThreadId(params.threadId)) {
      return chatThreadNotFound();
    }
    const thread = await get(
      chatThreadReadState({
        orgId: auth.orgId,
        threadId: params.threadId,
        userId: auth.userId,
      }),
    );
    signal.throwIfAborted();
    if (!thread) {
      return chatThreadNotFound();
    }
    return {
      status: 200 as const,
      body: { runs: [] },
    };
  },
);

const searchChatInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(chatSearchContract.search));
  const result = await get(
    chatSearch({
      userId: auth.userId,
      orgId: auth.orgId,
      keyword: query.keyword,
    }),
  );

  return {
    status: 200 as const,
    body: {
      results: result.results.map(
        ({ chatThreadId, matchedMessage, matchedRanges }) => {
          return { chatThreadId, matchedMessage, matchedRanges };
        },
      ),
    },
  };
});

export const chatThreadRoutes: readonly RouteEntry[] = [
  ...chatRelationsRoutes,
  createChatIndicatorsRoute(50),
  {
    route: chatThreadsContract.snapshot,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-thread:read",
        oauthScope: "okou:chat:read",
      },
      getChatThreadSnapshotInner$,
    ),
  },
  {
    route: chatThreadsContract.events,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-thread:read",
        oauthScope: "okou:chat:read",
      },
      listChatThreadLifecycleEventsInner$,
    ),
  },
  {
    route: chatThreadsContract.drafts,
    handler: authRoute(
      { requireOrganization: true },
      listChatThreadDraftsInner$,
    ),
  },
  ...chatThreadWorkspaceRoutes,
  {
    route: chatThreadByIdContract.get,
    handler: authRoute({ requireOrganization: true }, getChatThreadInner$),
    responseTransforms: chatThreadDetailTransforms,
  },
  {
    route: chatThreadArtifactsContract.list,
    handler: authRoute(
      { requireOrganization: true },
      listChatThreadArtifactsInner$,
    ),
  },
  {
    route: chatThreadEventsContract.catchUp,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
      },
      catchUpChatEventsInner$,
    ),
  },
  {
    route: chatThreadEventsContract.snapshot,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "chat-event:read",
        oauthScope: "okou:chat:read",
      },
      getChatEventSnapshotInner$,
    ),
  },
  {
    route: chatThreadEventsContract.rows,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "chat-event:read",
        oauthScope: "okou:chat:read",
      },
      listChatEventRowsInner$,
    ),
  },
  {
    route: chatSearchContract.search,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
        oauthScope: "okou:chat:read",
      },
      searchChatInner$,
    ),
  },
  ...chatThreadUsageRoutes,
  ...chatThreadEstimatesRoutes,
  ...chatThreadActivitySummaryRoutes,
  ...chatThreadFollowupRoutes,
  ...chatInputStatusRoutes,
  ...chatThreadArchiveAndMuteRoutes,
  ...chatResponseFeedbackRoutes,
  ...chatThreadsArtifactsSyncRoutes,
  ...chatThreadComputerUseHostRoutes,
  ...chatThreadConnectorSelectionRoutes,
  ...chatThreadCreateRoutes,
  ...chatThreadDeleteRoutes,
  ...chatThreadDraftGetRoutes,
  ...chatThreadGetRoutes,
  ...chatThreadMarkAllReadRoutes,
  ...chatThreadMarkReadRoutes,
  ...chatThreadMarkUnreadRoutes,
  ...chatThreadModelSelectionRoutes,
  ...chatThreadPatchRoutes,
  ...chatThreadPinRoutes,
  ...chatThreadPinOrderRoutes,
  ...chatThreadRenameRoutes,
  ...chatThreadUnpinRoutes,
];
