import { command, computed, type Computed } from "ccstate";
import { and, eq, getTableColumns, gt, isNotNull } from "drizzle-orm";
import type {
  BrowserSession,
  BrowserViewerConnection,
  BrowserViewerAcquisition,
} from "@okouai/api-contracts/contracts/browser";
import {
  RUNNER_BROWSER_CDP_URL_MAX_LENGTH,
  type RunnerBrowserConnection,
  type RunnerBrowserIdentity,
} from "@okouai/api-contracts/contracts/runner-browser";
import {
  BROWSER_MAX_SCREEN_HEIGHT,
  BROWSER_MIN_SCREEN_HEIGHT,
  BROWSER_PROVIDER_TIMEOUT_MINUTES,
  BROWSER_SCREEN_WIDTH,
} from "../../lib/browser-constants";
import type { BrowserDisplaySize } from "@okouai/core/browser-display";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { browserOwnerProfiles as profiles } from "@okouai/db/schema/browser-owner";
import { browserChatSessions as windows } from "@okouai/db/schema/browser-chat-session";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishBrowserSessionChangedSafely } from "../external/realtime";
import { settleIncludingAbort } from "../utils";
import {
  controlBrowserOwner$,
  authorityStillCurrent,
  browserRunnerAssignment,
  type BrowserPublicAuthority,
} from "./browser-owner.service";
import { allocateBrowserOwnerProfile$ } from "./browser-owner-profile.service";
import { createBrowserOwnerWindow$ } from "./browser-owner-window.service";
import {
  browserChatWindow,
  type BrowserChatWindow,
} from "./browser-chat-session";
import { ensureBrowserCapacity$ } from "./browser-capacity.service";
import {
  resolveBrowserScreenshotUrl$,
  captureAndStoreBrowserScreenshot$,
} from "./browser-screenshot.service";
import type { BrowserServiceError } from "./browser-error";
import {
  BrowserUseProviderError,
  browserUseWindowExists,
  browserUseNativeConnection,
  createBrowserUseSession,
  findBrowserUseSession,
  resizeBrowserUseSession,
  resolveBrowserUseViewerConnection,
  stopBrowserUseSessionForCleanup,
  type BrowserUseSession,
  type BrowserUseNativeConnection,
} from "./browser-use.service";
import {
  saveBrowserSnapshot$,
  browserLifetime,
} from "./browser-snapshot.service";
import {
  reconcileBrowsers$,
  stopBrowserForRestart$,
} from "./browser-reconcile.service";

type BrowserInput = {
  readonly operationId?: string;
  readonly initialDisplay?: BrowserDisplaySize;
  readonly name?: string;
  readonly aspectRatio?: number;
} & (
  | {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string;
      readonly chatThreadId?: string;
      readonly viewer?: boolean;
      readonly includeLiveUrl?: boolean;
      readonly runnerIdentity?: never;
    }
  | {
      readonly runId: string;
      readonly runnerIdentity: RunnerBrowserIdentity;
      readonly viewer?: never;
      readonly includeLiveUrl?: never;
    }
);
type Result<T> =
  { readonly kind: "ok"; readonly value: T } | BrowserServiceError;
type Profile = typeof profiles.$inferSelect;
type Window = BrowserChatWindow;
type Metadata = Pick<
  typeof windows.$inferSelect,
  "chatThreadId" | "orgId" | "userId" | "name" | "createdAt" | "updatedAt"
>;
const unavailable = (): BrowserServiceError => {
  return {
    kind: "error",
    status: 409,
    code: "BROWSER_RECLAIMING",
    message:
      "This Browser lifetime is unavailable; retry after its current setup or cleanup completes",
  };
};
const missing = (): BrowserServiceError => {
  return {
    kind: "error",
    status: 404,
    code: "BROWSER_NOT_FOUND",
    message: "Managed browser not found",
  };
};
function errorResult(error: unknown): BrowserServiceError {
  if (!(error instanceof BrowserUseProviderError)) {
    throw error;
  }
  return {
    kind: "error",
    status: error.status,
    code: error.code,
    message: error.message,
  };
}
async function provider<T>(
  request: Promise<T>,
  signal: AbortSignal,
): Promise<T> {
  const result = await settleIncludingAbort(request);
  signal.throwIfAborted();
  if (!result.ok) {
    throw result.error instanceof BrowserUseProviderError
      ? result.error
      : new BrowserUseProviderError(
          502,
          "BROWSER_USE_SHARED_OPERATION_FAILED",
          "Managed Browser operation could not be confirmed",
        );
  }
  return result.value;
}
function liveBrowserWindow(
  owner: BrowserPublicAuthority,
  profile: Profile,
  window: Pick<Window, "primaryWindowId">,
) {
  return and(
    browserLifetime(owner, profile, window),
    eq(windows.state, "active"),
    gt(windows.expiresAt, nowDate()),
    authorityStillCurrent(owner),
  );
}
const loadBrowserScreenshotUrl$ = command(
  async (
    { get, set },
    owner: Pick<BrowserPublicAuthority, "orgId" | "userId" | "chatThreadId">,
    signal: AbortSignal,
  ) => {
    const [chat] = await get(db$)
      .select({
        screenshotObjectKey: windows.screenshotObjectKey,
        screenshotUrl: windows.screenshotUrl,
      })
      .from(windows)
      .where(
        and(
          eq(windows.chatThreadId, owner.chatThreadId),
          eq(windows.orgId, owner.orgId),
          eq(windows.userId, owner.userId),
        ),
      );
    signal.throwIfAborted();
    return chat?.screenshotObjectKey && chat.screenshotUrl
      ? await set(
          resolveBrowserScreenshotUrl$,
          {
            ...owner,
            objectKey: chat.screenshotObjectKey,
            url: chat.screenshotUrl,
          },
          signal,
        )
      : null;
  },
);
function presentation(
  meta: Metadata,
  profile: Profile,
  window: Window | null,
  session: Pick<BrowserUseSession, "status" | "liveUrl"> | null,
  {
    screenshotUrl,
    includeLiveUrl = false,
  }: {
    readonly screenshotUrl: string | null;
    readonly includeLiveUrl?: boolean;
  },
): BrowserSession {
  const live =
    profile.status === "active" &&
    profile.timeoutAt > nowDate() &&
    window?.state === "active" &&
    window.expiresAt > nowDate() &&
    session?.status === "active";
  const metadata = {
    threadId: meta.chatThreadId,
    name: meta.name,
    viewerUrl: `${env("APP_URL")}/browsers/${meta.chatThreadId}`,
    screenshotUrl,
    timeoutMinutes: BROWSER_PROVIDER_TIMEOUT_MINUTES,
    createdAt: meta.createdAt.toISOString(),
    updatedAt: meta.updatedAt.toISOString(),
  };
  return live
    ? {
        ...metadata,
        status: "active",
        liveUrl: includeLiveUrl ? session.liveUrl : null,
        window: {
          instanceId: profile.instanceId,
          primaryWindowId: window.primaryWindowId,
        },
        idleExpiresAt: window.expiresAt.toISOString(),
        suspendedAt: null,
        suspensionReason: null,
      }
    : {
        ...metadata,
        status: "suspended",
        liveUrl: null,
        idleExpiresAt: null,
        suspendedAt: profile.updatedAt.toISOString(),
        suspensionReason: "idle",
      };
}

type BrowserInputNode = Computed<
  BrowserInput | null | Promise<BrowserInput | null>
>;

interface ProvisionBrowser {
  readonly initialDisplay?: BrowserDisplaySize;
  readonly owner: BrowserPublicAuthority;
  readonly previous: Profile | null;
}
// Publication and exact losing-candidate cleanup finish even if the HTTP caller disconnects.
const settleBrowserInstancePublication$ = command(
  async (
    { set },
    args: {
      readonly owner: BrowserPublicAuthority;
      readonly profile: Profile;
      readonly session: BrowserUseSession;
    },
  ): Promise<Result<Profile>> => {
    const { owner, profile, session } = args;
    const signal = AbortSignal.timeout(15_000);
    const publication = await settleIncludingAbort(
      set(
        controlBrowserOwner$,
        owner,
        {
          kind: "publish",
          instanceId: profile.instanceId,
          providerSessionId: session.id,
          timeoutAt: session.timeoutAt,
        },
        signal,
      ),
    );
    if (!publication.ok) {
      throw publication.error;
    }
    const db = set(writeDb$);
    if (publication.value.outcome !== "accepted") {
      const referenced = await db.$count(
        profiles,
        eq(profiles.providerSessionId, session.id),
      );
      if (referenced === 0) {
        await provider(
          stopBrowserUseSessionForCleanup(
            session.id,
            AbortSignal.timeout(15_000),
          ),
          signal,
        );
      }
      return unavailable();
    }
    signal.throwIfAborted();
    const [published] = await db
      .select()
      .from(profiles)
      .where(eq(profiles.instanceId, profile.instanceId));
    signal.throwIfAborted();
    return published ? { kind: "ok", value: published } : unavailable();
  },
);

const publishBrowserInstance$ = command(
  async (
    { set },
    args: {
      readonly owner: BrowserPublicAuthority;
      readonly profile: Profile;
      readonly initialDisplay?: BrowserDisplaySize;
    },
    signal: AbortSignal,
  ): Promise<Result<Profile>> => {
    const { owner, profile } = args;
    if (!profile.browserExtensionId) {
      throw new Error("A new shared Browser has no extension upload identity");
    }
    const creation = await settleIncludingAbort(
      createBrowserUseSession(
        {
          profileId: profile.providerProfileId,
          extensionId: profile.browserExtensionId,
          timeoutMinutes: BROWSER_PROVIDER_TIMEOUT_MINUTES,
          instanceId: profile.instanceId,
          initialDisplay: args.initialDisplay,
        },
        signal,
      ),
    );
    if (signal.aborted) {
      if (creation.ok) {
        await set(settleBrowserInstancePublication$, {
          owner,
          profile,
          session: creation.value,
        });
      }
      signal.throwIfAborted();
    }
    if (!creation.ok) {
      signal.throwIfAborted();
      throw creation.error;
    }
    const result = await set(settleBrowserInstancePublication$, {
      owner,
      profile,
      session: creation.value,
    });
    signal.throwIfAborted();
    return result;
  },
);

const provisionBrowserInstance$ = command(
  async (
    { get, set },
    args: ProvisionBrowser,
    signal: AbortSignal,
  ): Promise<
    Result<{ readonly profile: Profile; readonly created: boolean }>
  > => {
    if (args.previous && args.previous.status !== "stopped") {
      return { kind: "ok", value: { profile: args.previous, created: false } };
    }
    const db = get(db$);
    const capacity = await set(
      ensureBrowserCapacity$,
      args.owner.orgId,
      signal,
    );
    signal.throwIfAborted();
    if (capacity) {
      return capacity;
    }
    const allocation = await set(
      allocateBrowserOwnerProfile$,
      args.owner,
      args.previous,
      signal,
    );
    signal.throwIfAborted();
    if (allocation.outcome !== "accepted") {
      return unavailable();
    }
    const [currentProfile] = await db
      .select()
      .from(profiles)
      .where(
        and(
          eq(profiles.instanceId, allocation.profile.instanceId),
          eq(profiles.status, "creating"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!currentProfile) {
      return unavailable();
    }
    const published = await set(
      publishBrowserInstance$,
      {
        owner: args.owner,
        profile: currentProfile,
        initialDisplay: args.initialDisplay,
      },
      signal,
    );
    signal.throwIfAborted();
    return published.kind === "error"
      ? published
      : { kind: "ok", value: { profile: published.value, created: true } };
  },
);

interface AdmitBrowserWindow extends BrowserUseNativeConnection {
  readonly initialDisplay?: BrowserDisplaySize;
  readonly owner: BrowserPublicAuthority;
  readonly profile: Profile;
  readonly initial: boolean;
}

const admitBrowserWindow$ = command(
  async (
    { get, set },
    args: AdmitBrowserWindow,
    signal: AbortSignal,
  ): Promise<Result<Window>> => {
    const result = await set(
      createBrowserOwnerWindow$,
      {
        owner: args.owner,
        instanceId: args.profile.instanceId,
        cdpUrl: args.cdpUrl,
        extension: args.extension,
        initial: args.initial,
        initialDisplay: args.initialDisplay,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.outcome !== "accepted" || !result.window) {
      return unavailable();
    }
    const [window] = await get(db$)
      .select({
        chatThreadId: windows.chatThreadId,
        instanceId: windows.instanceId,
        state: windows.state,
        primaryWindowId: windows.primaryWindowId,
        expiresAt: windows.expiresAt,
      })
      .from(windows)
      .where(liveBrowserWindow(args.owner, args.profile, result.window));
    signal.throwIfAborted();
    const binding = window ? browserChatWindow(window) : null;
    return binding ? { kind: "ok", value: binding } : unavailable();
  },
);

const publishBrowserMetadata$ = command(
  async (
    { set },
    args: {
      readonly owner: BrowserPublicAuthority;
      readonly input: BrowserInput;
      readonly profile: Profile;
      readonly window: Window;
      readonly notify: boolean;
    },
    signal: AbortSignal,
  ): Promise<Result<Metadata>> => {
    const { owner, input, profile, window } = args;
    const db = set(writeDb$);
    const [meta] = await db
      .update(windows)
      .set({ name: input.name ?? windows.name, updatedAt: nowDate() })
      .where(liveBrowserWindow(owner, profile, window))
      .returning({
        chatThreadId: windows.chatThreadId,
        orgId: windows.orgId,
        userId: windows.userId,
        name: windows.name,
        createdAt: windows.createdAt,
        updatedAt: windows.updatedAt,
      });
    signal.throwIfAborted();
    if (!meta) {
      return unavailable();
    }
    if (!args.notify) {
      return { kind: "ok", value: meta };
    }
    await publishBrowserSessionChangedSafely(owner.userId, {
      threadId: owner.chatThreadId,
      ...(input.viewer && input.operationId
        ? { operationId: input.operationId }
        : {}),
    });
    signal.throwIfAborted();
    // The notification can outlive the assignment that published the metadata.
    const [confirmed] = await db
      .select({ id: windows.chatThreadId })
      .from(windows)
      .where(liveBrowserWindow(owner, profile, window));
    signal.throwIfAborted();
    return confirmed ? { kind: "ok", value: meta } : unavailable();
  },
);

function browserRunEnded() {
  return {
    kind: "error",
    status: 409,
    code: "BROWSER_RUN_ENDED",
    message: "The chat run already ended",
  } as const;
}

function isActiveBrowserRunStatus(status: string | null): boolean {
  return status === "pending" || status === "running";
}

function browserContext(input$: BrowserInputNode) {
  const runnerOwner$ = computed(async (get) => {
    const input = await get(input$);
    if (!input?.runnerIdentity) {
      return null;
    }
    const [thread] = await get(db$)
      .select({
        orgId: chatThreads.orgId,
        userId: chatThreads.userId,
        chatThreadId: chatThreads.id,
      })
      .from(activeAgentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, activeAgentRuns.chatThreadId),
          eq(chatThreads.orgId, activeAgentRuns.orgId),
          eq(chatThreads.userId, activeAgentRuns.userId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, input.runId),
          isNotNull(activeAgentRuns.triggerSource),
          browserRunnerAssignment(input.runnerIdentity),
        ),
      )
      .limit(1);
    return thread
      ? { ...thread, runId: input.runId, runnerIdentity: input.runnerIdentity }
      : null;
  });

  const activeRun$ = computed(async (get) => {
    const input = await get(input$);
    if (!input || input.runnerIdentity || !input.runId) {
      return undefined;
    }
    const [run] = await get(db$)
      .select({
        chatThreadId: activeAgentRuns.chatThreadId,
        status: activeAgentRuns.status,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, input.runId),
          eq(activeAgentRuns.orgId, input.orgId),
          eq(activeAgentRuns.userId, input.userId),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .limit(1);
    return run;
  });

  const ownedThread$ = computed(async (get) => {
    const input = await get(input$);
    if (!input || input.runnerIdentity) {
      return null;
    }
    const run = await get(activeRun$);
    const threadId = input.chatThreadId ?? run?.chatThreadId;
    if (!threadId) {
      return null;
    }
    const [owned] = await get(db$)
      .select({ chatThreadId: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, threadId),
          eq(chatThreads.userId, input.userId),
          eq(chatThreads.orgId, input.orgId),
        ),
      )
      .limit(1);
    return owned ?? null;
  });

  return computed(async (get) => {
    const input = await get(input$);
    if (!input) {
      return missing();
    }
    if (!input.runnerIdentity && !input.runId && !input.chatThreadId) {
      return {
        kind: "error",
        status: 400,
        code: "BROWSER_RUN_REQUIRED",
        message: "Managed Browser requires a chat Run",
      } as const;
    }
    if (input.runnerIdentity) {
      const owner = await get(runnerOwner$);
      return owner ? ({ kind: "ok", owner, input } as const) : missing();
    }
    const run = await get(activeRun$);
    if (input.runId && !run) {
      const threadValid = input.chatThreadId
        ? (await get(ownedThread$)) !== null
        : true;
      return threadValid ? browserRunEnded() : missing();
    }
    const chatThreadId = input.chatThreadId ?? run?.chatThreadId;
    if (!chatThreadId || (run && run.chatThreadId !== chatThreadId)) {
      return missing();
    }
    const row = await get(ownedThread$);
    if (!row) {
      return missing();
    }
    if (run && !isActiveBrowserRunStatus(run.status)) {
      return browserRunEnded();
    }
    const owner: BrowserPublicAuthority = {
      orgId: input.orgId,
      userId: input.userId,
      chatThreadId: row.chatThreadId,
      ...(input.runId ? { runId: input.runId } : {}),
    };
    return { kind: "ok", owner, input } as const;
  });
}

function browserView(context$: ReturnType<typeof browserContext>) {
  return computed(async (get) => {
    const ctx = await get(context$);
    if (ctx.kind === "error") {
      return null;
    }
    const [view] = await get(db$)
      .select({
        profile: getTableColumns(profiles),
        browser: {
          chatThreadId: windows.chatThreadId,
          instanceId: windows.instanceId,
          state: windows.state,
          primaryWindowId: windows.primaryWindowId,
          expiresAt: windows.expiresAt,
          orgId: windows.orgId,
          userId: windows.userId,
          name: windows.name,
          createdAt: windows.createdAt,
          updatedAt: windows.updatedAt,
        },
      })
      .from(profiles)
      .leftJoin(
        windows,
        and(
          eq(windows.chatThreadId, ctx.owner.chatThreadId),
          eq(windows.orgId, ctx.owner.orgId),
          eq(windows.userId, ctx.owner.userId),
        ),
      )
      .where(
        and(
          eq(profiles.orgId, ctx.owner.orgId),
          eq(profiles.userId, ctx.owner.userId),
        ),
      );
    return view
      ? {
          ...view,
          window: view.browser ? browserChatWindow(view.browser) : null,
        }
      : null;
  });
}

function browserPresent(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async (
      { get, set },
      includeViewer: boolean,
      signal: AbortSignal,
    ): Promise<Result<BrowserViewerAcquisition>> => {
      const ctx = await get(context$);
      signal.throwIfAborted();
      if (ctx.kind === "error") {
        return ctx;
      }
      const view = await get(view$);
      signal.throwIfAborted();
      if (!view?.browser) {
        return missing();
      }
      const browser = view.browser;
      const operation = await settleIncludingAbort(
        (async (): Promise<Result<BrowserViewerAcquisition>> => {
          const session =
            view.profile.status === "active" && view.profile.providerSessionId
              ? await provider(
                  findBrowserUseSession(view.profile.providerSessionId, signal),
                  signal,
                )
              : null;
          const screenshotUrl = await set(
            loadBrowserScreenshotUrl$,
            ctx.owner,
            signal,
          );
          const currentBrowser = presentation(
            browser,
            view.profile,
            view.window,
            session,
            { screenshotUrl, includeLiveUrl: ctx.input.includeLiveUrl },
          );
          if (includeViewer && currentBrowser.status === "active") {
            if (!session?.cdpUrl) {
              return unavailable();
            }
            const viewer = await set(
              confirmBrowserViewer$,
              ctx.owner,
              {
                browser: currentBrowser,
                ...browserUseNativeConnection(session),
              },
              signal,
            );
            return viewer.kind === "error"
              ? viewer
              : {
                  kind: "ok",
                  value: {
                    browser: viewer.value.browser,
                    viewer: viewer.value,
                  },
                };
          }
          return {
            kind: "ok",
            value: {
              browser: currentBrowser,
              ...(includeViewer ? { viewer: null } : {}),
            },
          };
        })(),
      );
      signal.throwIfAborted();
      return operation.ok ? operation.value : errorResult(operation.error);
    },
  );
}

const resolveBrowserWindow$ = command(
  async (
    { set },
    args: AdmitBrowserWindow & { readonly window: Window | null },
    signal: AbortSignal,
  ): Promise<Result<Window> | null> => {
    let window = args.window;
    if (window) {
      if (
        window.state !== "active" ||
        window.expiresAt <= nowDate() ||
        !(await provider(
          browserUseWindowExists(args, window.primaryWindowId, signal),
          signal,
        ))
      ) {
        return null;
      }
    } else {
      const admitted = await set(admitBrowserWindow$, args, signal);
      signal.throwIfAborted();
      if (admitted.kind === "error") {
        return admitted;
      }
      window = admitted.value;
    }
    const renewed = await set(
      controlBrowserOwner$,
      args.owner,
      {
        kind: "renew",
        instanceId: args.profile.instanceId,
        primaryWindowId: window.primaryWindowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (renewed.outcome !== "accepted" || !renewed.window) {
      return unavailable();
    }
    return {
      kind: "ok",
      value: {
        ...window,
        expiresAt: renewed.window.expiresAt,
      },
    };
  },
);

const connectBrowser$ = command(
  async (
    { set },
    args: {
      readonly owner: BrowserPublicAuthority;
      readonly input: BrowserInput;
      readonly profile: Profile;
      readonly window: Window | null;
      readonly previousName?: string;
      readonly initial: boolean;
    },
    signal: AbortSignal,
  ): Promise<Result<RunnerBrowserConnection> | null> => {
    const { owner, input, profile } = args;
    if (
      profile.status !== "active" ||
      !profile.providerSessionId ||
      profile.timeoutAt <= nowDate()
    ) {
      return null;
    }
    const session = await provider(
      findBrowserUseSession(profile.providerSessionId, signal),
      signal,
    );
    if (!session || session.status !== "active") {
      return null;
    }
    if (!session.cdpUrl) {
      return unavailable();
    }
    if (
      Buffer.byteLength(session.cdpUrl, "utf8") >
      RUNNER_BROWSER_CDP_URL_MAX_LENGTH
    ) {
      return {
        kind: "error",
        status: 502,
        code: "BROWSER_USE_INVALID_RESPONSE",
        message: "Managed browser provider returned an oversized CDP URL",
      };
    }
    const connection = browserUseNativeConnection(session);
    const resolved = await set(
      resolveBrowserWindow$,
      {
        owner,
        profile,
        ...connection,
        initial: args.initial,
        initialDisplay: input.initialDisplay,
        window: args.window,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!resolved || resolved.kind === "error") {
      return resolved;
    }
    const window = resolved.value;
    // Pure active-window reuse only extends the lease (like browserLease); only
    // new bindings, explicit viewer opens, or name changes need realtime fanout.
    const notify =
      args.window === null ||
      Boolean(input.viewer) ||
      (input.name !== undefined && input.name !== args.previousName);
    const meta = await set(
      publishBrowserMetadata$,
      { owner, input, profile, window, notify },
      signal,
    );
    signal.throwIfAborted();
    if (meta.kind === "error") {
      return meta;
    }
    const browser = presentation(meta.value, profile, window, session, {
      screenshotUrl: null,
      includeLiveUrl: input.includeLiveUrl,
    });
    if (browser.status !== "active") {
      return unavailable();
    }
    return {
      kind: "ok",
      value: {
        browser,
        cdpUrl: session.cdpUrl,
        extension: connection.extension,
      },
    };
  },
);

function browserOpen(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  // Reclamation can replace the binding captured by the initial computed read.
  const reconciledView$ = browserView(context$);
  return command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<Result<RunnerBrowserConnection>> => {
      const ctx = await get(context$);
      signal.throwIfAborted();
      if (ctx.kind === "error") {
        return ctx;
      }
      const current = await get(view$);
      signal.throwIfAborted();
      if (
        current?.window?.state === "active" &&
        current.window.instanceId === current.profile.instanceId &&
        current.window.expiresAt > nowDate()
      ) {
        // Validate once, immediately before the exact atomic renewal. Only a
        // definitively unready Browser needs reclamation; failures are not retried.
        const reused = await settleIncludingAbort(
          set(
            connectBrowser$,
            {
              owner: ctx.owner,
              input: ctx.input,
              profile: current.profile,
              window: current.window,
              previousName: current.browser?.name,
              initial: false,
            },
            signal,
          ),
        );
        signal.throwIfAborted();
        if (!reused.ok) {
          return errorResult(reused.error);
        }
        if (reused.value) {
          return reused.value;
        }
      }
      // Reclaim expired lifetimes before the graph captures its current rows.
      await set(
        reconcileBrowsers$,
        {
          ...ctx.owner,
          operationId: ctx.input.viewer ? ctx.input.operationId : undefined,
        },
        signal,
      );
      signal.throwIfAborted();
      const view = await get(reconciledView$);
      signal.throwIfAborted();
      const operation = await settleIncludingAbort(
        (async (): Promise<Result<RunnerBrowserConnection>> => {
          const provisioned = await set(
            provisionBrowserInstance$,
            {
              owner: ctx.owner,
              previous: view?.profile ?? null,
              initialDisplay: ctx.input.initialDisplay,
            },
            signal,
          );
          signal.throwIfAborted();
          if (provisioned.kind === "error") {
            return provisioned;
          }
          const { profile, created } = provisioned.value;
          const connected = await set(
            connectBrowser$,
            {
              owner: ctx.owner,
              input: ctx.input,
              profile,
              initial: created,
              window:
                view?.profile.instanceId === profile.instanceId
                  ? view.window
                  : null,
              previousName: view?.browser?.name,
            },
            signal,
          );
          signal.throwIfAborted();
          return connected ?? unavailable();
        })(),
      );
      signal.throwIfAborted();
      return operation.ok ? operation.value : errorResult(operation.error);
    },
  );
}

function browserLease(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<Result<BrowserSession>> => {
      const ctx = await get(context$);
      signal.throwIfAborted();
      if (ctx.kind === "error") {
        return ctx;
      }
      const view = await get(view$);
      signal.throwIfAborted();
      if (!view?.window || !view.browser) {
        return missing();
      }
      const window = view.window;
      const health = await settleIncludingAbort(async () => {
        if (!view.profile.providerSessionId) {
          return null;
        }
        const session = await provider(
          findBrowserUseSession(view.profile.providerSessionId, signal),
          signal,
        );
        return session?.status === "active" &&
          session.cdpUrl &&
          (await provider(
            browserUseWindowExists(
              browserUseNativeConnection(session),
              window.primaryWindowId,
              signal,
            ),
            signal,
          ))
          ? session
          : null;
      });
      signal.throwIfAborted();
      if (!health.ok) {
        return errorResult(health.error);
      }
      if (!health.value) {
        await set(reconcileBrowsers$, ctx.owner, signal);
        return unavailable();
      }
      const result = await set(
        controlBrowserOwner$,
        ctx.owner,
        {
          kind: "renew",
          instanceId: view.profile.instanceId,
          primaryWindowId: view.window.primaryWindowId,
        },
        signal,
      );
      if (result.outcome !== "accepted" || !result.window) {
        return unavailable();
      }
      const browser = presentation(
        view.browser,
        view.profile,
        {
          ...view.window,
          expiresAt: result.window.expiresAt,
        },
        health.value,
        {
          screenshotUrl: await set(
            loadBrowserScreenshotUrl$,
            ctx.owner,
            signal,
          ),
          includeLiveUrl: ctx.input.includeLiveUrl,
        },
      );
      return { kind: "ok", value: browser };
    },
  );
}

function browserRestart(context$: ReturnType<typeof browserContext>) {
  return command(
    async (
      { get, set },
      instanceId: string,
      signal: AbortSignal,
    ): Promise<Result<{ ok: true }>> => {
      const ctx = await get(context$);
      signal.throwIfAborted();
      if (ctx.kind === "error") {
        return ctx;
      }
      const result = await settleIncludingAbort(
        provider(
          set(stopBrowserForRestart$, ctx.owner, instanceId, signal),
          signal,
        ),
      );
      signal.throwIfAborted();
      if (!result.ok) {
        return errorResult(result.error);
      }
      return result.value ? { kind: "ok", value: { ok: true } } : unavailable();
    },
  );
}

function browserResize(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<Result<BrowserSession>> => {
      const ctx = await get(context$);
      signal.throwIfAborted();
      if (ctx.kind === "error") {
        return ctx;
      }
      const view = await get(view$);
      signal.throwIfAborted();
      if (
        !view?.window ||
        !view.browser ||
        view.profile.status !== "active" ||
        !view.profile.providerSessionId ||
        view.window.expiresAt <= nowDate() ||
        !ctx.input.aspectRatio
      ) {
        return unavailable();
      }
      const { window, browser } = view;
      const providerSessionId = view.profile.providerSessionId;
      const aspectRatio = ctx.input.aspectRatio;
      const operation = await settleIncludingAbort(
        (async (): Promise<Result<BrowserSession>> => {
          const session = await provider(
            findBrowserUseSession(providerSessionId, signal),
            signal,
          );
          if (!session || session.status !== "active" || !session.cdpUrl) {
            return unavailable();
          }
          const height = Math.min(
            BROWSER_MAX_SCREEN_HEIGHT,
            Math.max(
              BROWSER_MIN_SCREEN_HEIGHT,
              Math.round(BROWSER_SCREEN_WIDTH / aspectRatio),
            ),
          );
          await provider(
            resizeBrowserUseSession(
              session.cdpUrl,
              BROWSER_SCREEN_WIDTH,
              height,
              window.primaryWindowId,
              signal,
            ),
            signal,
          );
          const [currentWindow] = await get(db$)
            .select({
              chatThreadId: windows.chatThreadId,
              instanceId: windows.instanceId,
              state: windows.state,
              primaryWindowId: windows.primaryWindowId,
              expiresAt: windows.expiresAt,
            })
            .from(windows)
            .where(
              and(
                browserLifetime(ctx.owner, view.profile, window),
                eq(windows.state, "active"),
                gt(windows.expiresAt, nowDate()),
              ),
            )
            .limit(1);
          if (!currentWindow) {
            return unavailable();
          }
          return {
            kind: "ok",
            value: presentation(
              browser,
              view.profile,
              browserChatWindow(currentWindow),
              session,
              {
                screenshotUrl: await set(
                  loadBrowserScreenshotUrl$,
                  ctx.owner,
                  signal,
                ),
                includeLiveUrl: ctx.input.includeLiveUrl,
              },
            ),
          };
        })(),
      );
      signal.throwIfAborted();
      return operation.ok ? operation.value : errorResult(operation.error);
    },
  );
}

// One finite acquisition owns remote address resolution and final publication.
// No provider URL is accepted after its instance/window or authority has changed.
const confirmBrowserViewer$ = command(
  async (
    { get },
    owner: BrowserPublicAuthority,
    connection: RunnerBrowserConnection,
    signal: AbortSignal,
  ): Promise<Result<BrowserViewerConnection>> => {
    const identity = connection.browser.window;
    const cdpUrl = await provider(
      resolveBrowserUseViewerConnection(
        connection.cdpUrl,
        connection.browser.liveUrl,
        signal,
      ),
      signal,
    );
    const [binding] = await get(db$)
      .select({ expiresAt: windows.expiresAt, timeoutAt: profiles.timeoutAt })
      .from(windows)
      .innerJoin(
        profiles,
        and(
          eq(profiles.instanceId, windows.instanceId),
          eq(profiles.orgId, owner.orgId),
          eq(profiles.userId, owner.userId),
          eq(profiles.status, "active"),
          isNotNull(profiles.providerSessionId),
          gt(profiles.timeoutAt, nowDate()),
        ),
      )
      .where(
        and(
          eq(windows.chatThreadId, owner.chatThreadId),
          eq(windows.orgId, owner.orgId),
          eq(windows.userId, owner.userId),
          eq(windows.instanceId, identity.instanceId),
          eq(windows.primaryWindowId, identity.primaryWindowId),
          eq(windows.state, "active"),
          gt(windows.expiresAt, nowDate()),
          authorityStillCurrent(owner),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return binding &&
      binding.expiresAt !== null &&
      binding.expiresAt > nowDate() &&
      binding.timeoutAt > nowDate()
      ? {
          kind: "ok",
          value: {
            ...connection,
            browser: {
              ...connection.browser,
              idleExpiresAt: binding.expiresAt.toISOString(),
            },
            cdpUrl,
          },
        }
      : unavailable();
  },
);

function browserClose(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<Result<Record<string, never>>> => {
      const ctx = await get(context$);
      signal.throwIfAborted();
      if (ctx.kind === "error") {
        return ctx;
      }
      const view = await get(view$);
      signal.throwIfAborted();
      if (
        view?.window &&
        view.browser &&
        view.profile.status === "active" &&
        view.profile.providerSessionId
      ) {
        const { window, browser } = view;
        const providerSessionId = view.profile.providerSessionId;
        const operation = await settleIncludingAbort(
          (async (): Promise<Result<Record<string, never>>> => {
            const session = await provider(
              findBrowserUseSession(providerSessionId, signal),
              signal,
            );
            if (session && session.status === "active" && session.cdpUrl) {
              const captured = await set(
                saveBrowserSnapshot$,
                {
                  owner: ctx.owner,
                  profile: view.profile,
                  window,
                  ...browserUseNativeConnection(session),
                },
                signal,
              );
              if (captured) {
                await set(captureAndStoreBrowserScreenshot$, browser, {
                  providerSessionId,
                  window: {
                    instanceId: view.profile.instanceId,
                    primaryWindowId: window.primaryWindowId,
                  },
                });
              }
            }
            return { kind: "ok", value: {} };
          })(),
        );
        signal.throwIfAborted();
        return operation.ok ? operation.value : errorResult(operation.error);
      }
      return { kind: "ok", value: {} };
    },
  );
}

export function createBrowserGraph(input$: BrowserInputNode) {
  const context$ = browserContext(input$);
  const view$ = browserView(context$);
  const openNative$ = browserOpen(context$, view$);
  const open$ = command(async ({ get, set }, signal: AbortSignal) => {
    const result = await set(openNative$, signal);
    signal.throwIfAborted();
    const ctx = await get(context$);
    signal.throwIfAborted();
    if (result.kind === "error" || ctx.kind === "error" || !ctx.input.viewer) {
      return result;
    }
    const viewer = await settleIncludingAbort(
      set(confirmBrowserViewer$, ctx.owner, result.value, signal),
    );
    signal.throwIfAborted();
    return viewer.ok ? viewer.value : errorResult(viewer.error);
  });
  return {
    present$: browserPresent(context$, view$),
    open$,
    restart$: browserRestart(context$),
    lease$: browserLease(context$, view$),
    resize$: browserResize(context$, view$),
    close$: browserClose(context$, view$),
  };
}
