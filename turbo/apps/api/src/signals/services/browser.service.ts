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
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { persistRunReminder$ } from "./run-budget-input.service";
import { publishBrowserSessionChangedSafely$ } from "../external/realtime";
import { requireRunnerControl } from "../external/runner-control";
import { runnerControlRunFields } from "./runner-control.service";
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
  browserChatWindowColumns,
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
  BrowserUseTimeoutError,
  BrowserUseWindowHealthTimeoutError,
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
  browserWindowFailure,
  reconcileBrowsers$,
  stopBrowserForRestart$,
  type SharedProbeFailure,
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
  | "chatThreadId"
  | "orgId"
  | "userId"
  | "name"
  | "createdAt"
  | "updatedAt"
  | "screenshotObjectKey"
  | "screenshotUrl"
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
const L = logger("Browser");

interface ProviderFailureContext {
  readonly operation:
    | "present"
    | "open-reuse"
    | "open"
    | "lease"
    | "restart"
    | "resize"
    | "close"
    | "viewer";
  readonly instanceId?: string;
}

function errorResult(
  error: unknown,
  context: ProviderFailureContext,
  check?: SharedProbeFailure,
): BrowserServiceError {
  if (!(error instanceof BrowserUseProviderError)) {
    throw error;
  }
  L.warn("Managed browser provider request failed", {
    operation: context.operation,
    ...(context.instanceId ? { instanceId: context.instanceId } : {}),
    ...(error instanceof BrowserUseTimeoutError && error.phase
      ? { phase: error.phase }
      : {}),
    ...check,
    errorCode: error.code,
    mappedHttpStatus: error.status,
    ...(error.upstreamHttpStatus !== undefined
      ? { upstreamHttpStatus: error.upstreamHttpStatus }
      : {}),
  });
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
async function runProviderResult<T>(
  context: ProviderFailureContext,
  signal: AbortSignal,
  work: () => Promise<Result<T>>,
): Promise<Result<T>> {
  const operation = await settleIncludingAbort(work);
  signal.throwIfAborted();
  return operation.ok ? operation.value : errorResult(operation.error, context);
}
const browserMetadataColumns = Object.freeze({
  chatThreadId: windows.chatThreadId,
  orgId: windows.orgId,
  userId: windows.userId,
  name: windows.name,
  createdAt: windows.createdAt,
  updatedAt: windows.updatedAt,
  screenshotObjectKey: windows.screenshotObjectKey,
  screenshotUrl: windows.screenshotUrl,
});

function isLiveBrowserSession(
  session: BrowserUseSession | null,
): session is Extract<BrowserUseSession, { status: "active" }> & {
  readonly cdpUrl: string;
} {
  return session?.status === "active" && session.cdpUrl !== null;
}

function findActiveBrowserSession(profile: Profile, signal: AbortSignal) {
  return provider(lookupActiveBrowserSession(profile, signal), signal);
}

async function lookupActiveBrowserSession(
  profile: Profile,
  signal: AbortSignal,
): Promise<BrowserUseSession | null> {
  if (profile.status !== "active" || !profile.providerSessionId) {
    return null;
  }
  return await findBrowserUseSession(profile.providerSessionId, signal);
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

const presentBrowserWithScreenshot$ = command(
  async (
    { set },
    args: {
      readonly owner: BrowserPublicAuthority;
      readonly meta: Metadata;
      readonly profile: Profile;
      readonly window: Window | null;
      readonly session: Pick<BrowserUseSession, "status" | "liveUrl"> | null;
      readonly includeLiveUrl?: boolean;
    },
    signal: AbortSignal,
  ): Promise<BrowserSession> => {
    const screenshotUrl =
      args.meta.screenshotObjectKey && args.meta.screenshotUrl
        ? await set(
            resolveBrowserScreenshotUrl$,
            {
              ...args.owner,
              objectKey: args.meta.screenshotObjectKey,
              url: args.meta.screenshotUrl,
            },
            signal,
          )
        : null;
    return presentation(args.meta, args.profile, args.window, args.session, {
      screenshotUrl,
      includeLiveUrl: args.includeLiveUrl,
    });
  },
);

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

const provisionBrowserInstance$ = command(
  async (
    { get, set },
    args: ProvisionBrowser,
    signal: AbortSignal,
  ): Promise<
    Result<{
      readonly profile: Profile;
      readonly created: boolean;
      readonly session?: BrowserUseSession;
    }>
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
    if (!currentProfile.browserExtensionId) {
      throw new Error("A new shared Browser has no extension upload identity");
    }
    const extensionId = currentProfile.browserExtensionId;
    return await runProviderResult(
      { operation: "open", instanceId: currentProfile.instanceId },
      signal,
      async () => {
        const creation = await settleIncludingAbort(
          createBrowserUseSession(
            {
              profileId: currentProfile.providerProfileId,
              extensionId,
              timeoutMinutes: BROWSER_PROVIDER_TIMEOUT_MINUTES,
              instanceId: currentProfile.instanceId,
              initialDisplay: args.initialDisplay,
            },
            signal,
          ),
        );
        if (signal.aborted) {
          if (creation.ok) {
            await set(settleBrowserInstancePublication$, {
              owner: args.owner,
              profile: currentProfile,
              session: creation.value,
            });
          }
          signal.throwIfAborted();
        }
        if (!creation.ok) {
          throw creation.error;
        }
        const published = await set(settleBrowserInstancePublication$, {
          owner: args.owner,
          profile: currentProfile,
          session: creation.value,
        });
        signal.throwIfAborted();
        return published.kind === "error"
          ? published
          : {
              kind: "ok",
              value: {
                profile: published.value,
                created: true,
                session: creation.value,
              },
            };
      },
    );
  },
);

interface AdmitBrowserWindow extends BrowserUseNativeConnection {
  readonly initialDisplay?: BrowserDisplaySize;
  readonly owner: BrowserPublicAuthority;
  readonly profile: Profile;
  readonly initial: boolean;
}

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
      .returning(browserMetadataColumns);
    signal.throwIfAborted();
    if (!meta) {
      return unavailable();
    }
    if (!args.notify) {
      return { kind: "ok", value: meta };
    }
    await set(publishBrowserSessionChangedSafely$, owner, {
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
          ...browserChatWindowColumns(windows),
          ...browserMetadataColumns,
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

const loadContextAndView$ = command(
  async (
    { get },
    context$: ReturnType<typeof browserContext>,
    view$: ReturnType<typeof browserView>,
    signal: AbortSignal,
  ) => {
    const ctx = await get(context$);
    signal.throwIfAborted();
    if (ctx.kind === "error") {
      return ctx;
    }
    const view = await get(view$);
    signal.throwIfAborted();
    return { kind: "ok" as const, ctx, view };
  },
);

function browserPresent(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async (
      { set },
      includeViewer: boolean,
      signal: AbortSignal,
    ): Promise<Result<BrowserViewerAcquisition>> => {
      const loaded = await set(loadContextAndView$, context$, view$, signal);
      if (loaded.kind === "error") {
        return loaded;
      }
      const { ctx, view } = loaded;
      if (!view?.browser) {
        return missing();
      }
      const browser = view.browser;
      return await runProviderResult<BrowserViewerAcquisition>(
        { operation: "present", instanceId: view.profile.instanceId },
        signal,
        async () => {
          const session = await findActiveBrowserSession(view.profile, signal);
          const currentBrowser = await set(
            presentBrowserWithScreenshot$,
            {
              owner: ctx.owner,
              meta: browser,
              profile: view.profile,
              window: view.window,
              session,
              includeLiveUrl: ctx.input.includeLiveUrl,
            },
            signal,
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
        },
      );
    },
  );
}

type WindowOperation = "lease" | "open-reuse";

function windowCheckFailure(
  operation: WindowOperation,
  window: Window,
  phase: SharedProbeFailure["phase"],
  error: unknown,
): BrowserServiceError {
  const retry =
    operation === "lease"
      ? "The lease was not extended. Retry the renewal."
      : "Retry opening the browser.";
  const failure = browserWindowFailure(error);
  if (phase === "check-native-window") {
    // An interrupted read leaves the window's existence unknown. Fail the
    // request without renewing or reclaiming the binding.
    if (error instanceof BrowserUseWindowHealthTimeoutError) {
      return {
        kind: "error",
        status: error.status,
        code: error.code,
        message: `The browser window check timed out. ${retry}`,
      };
    }
    if (
      failure.errorKind === "transport" &&
      failure.socketSource === "native-close" &&
      failure.closeCode === 1006
    ) {
      return {
        kind: "error",
        status: 502,
        code: "BROWSER_USE_SHARED_OPERATION_FAILED",
        message: `The browser window check was interrupted. ${retry}`,
      };
    }
  }

  const providerError =
    error instanceof BrowserUseProviderError ? error : undefined;
  // A provider 502 message can contain the upstream response body.
  const mapped =
    providerError?.status === 503
      ? providerError
      : new BrowserUseProviderError(
          502,
          providerError?.code ?? "BROWSER_USE_SHARED_OPERATION_FAILED",
          phase === "find-provider"
            ? `The browser session lookup failed. ${retry}`
            : `The browser window check failed. ${retry}`,
          providerError?.upstreamHttpStatus,
        );
  return errorResult(
    mapped,
    { operation, instanceId: window.instanceId },
    { phase, primaryWindowId: window.primaryWindowId, failure },
  );
}

async function lookupWindowSession(
  operation: WindowOperation,
  profile: Profile,
  window: Window,
  signal: AbortSignal,
): Promise<Result<BrowserUseSession | null>> {
  const found = await settleIncludingAbort(
    lookupActiveBrowserSession(profile, signal),
  );
  signal.throwIfAborted();
  return found.ok
    ? { kind: "ok", value: found.value }
    : windowCheckFailure(operation, window, "find-provider", found.error);
}

async function checkNativeWindow(
  operation: WindowOperation,
  connection: BrowserUseNativeConnection,
  window: Window,
  signal: AbortSignal,
): Promise<Result<boolean>> {
  const health = await settleIncludingAbort(
    browserUseWindowExists(connection, window.primaryWindowId, signal),
  );
  signal.throwIfAborted();
  return health.ok
    ? { kind: "ok", value: health.value }
    : windowCheckFailure(
        operation,
        window,
        "check-native-window",
        health.error,
      );
}

const resolveBrowserWindow$ = command(
  async (
    { get, set },
    args: AdmitBrowserWindow & { readonly window: Window | null },
    signal: AbortSignal,
  ): Promise<Result<Window> | null> => {
    let window = args.window;
    if (window) {
      if (window.state !== "active" || window.expiresAt <= nowDate()) {
        return null;
      }
      const checked = await checkNativeWindow(
        "open-reuse",
        args,
        window,
        signal,
      );
      if (checked.kind === "error") {
        return checked;
      }
      if (!checked.value) {
        return null;
      }
    } else {
      const admitted = await set(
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
      if (admitted.outcome !== "accepted" || !admitted.window) {
        return unavailable();
      }
      const [row] = await get(db$)
        .select(browserChatWindowColumns(windows))
        .from(windows)
        .where(liveBrowserWindow(args.owner, args.profile, admitted.window));
      signal.throwIfAborted();
      const binding = row ? browserChatWindow(row) : null;
      if (!binding) {
        return unavailable();
      }
      window = binding;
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
      readonly session?: BrowserUseSession;
    },
    signal: AbortSignal,
  ): Promise<Result<RunnerBrowserConnection> | null> => {
    const { owner, input, profile } = args;
    if (profile.timeoutAt <= nowDate()) {
      return null;
    }
    let session: BrowserUseSession | null;
    if (
      args.session &&
      profile.status === "active" &&
      profile.providerSessionId === args.session.id
    ) {
      session = args.session;
    } else if (args.window) {
      const found = await lookupWindowSession(
        "open-reuse",
        profile,
        args.window,
        signal,
      );
      if (found.kind === "error") {
        return found;
      }
      session = found.value;
    } else {
      session = await findActiveBrowserSession(profile, signal);
    }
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
      const loaded = await set(loadContextAndView$, context$, view$, signal);
      if (loaded.kind === "error") {
        return loaded;
      }
      const { ctx, view: current } = loaded;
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
          return errorResult(reused.error, {
            operation: "open-reuse",
            instanceId: current.profile.instanceId,
          });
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
      let activeInstanceId =
        view && view.profile.status !== "stopped"
          ? view.profile.instanceId
          : undefined;
      const opened = await settleIncludingAbort(async () => {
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
        const { profile, created, session } = provisioned.value;
        activeInstanceId = profile.instanceId;
        const connected = await set(
          connectBrowser$,
          {
            owner: ctx.owner,
            input: ctx.input,
            profile,
            initial: created,
            session,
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
      });
      signal.throwIfAborted();
      return opened.ok
        ? opened.value
        : errorResult(opened.error, {
            operation: "open",
            instanceId: activeInstanceId,
          });
    },
  );
}

function browserLease(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async ({ set }, signal: AbortSignal): Promise<Result<BrowserSession>> => {
      const loaded = await set(loadContextAndView$, context$, view$, signal);
      if (loaded.kind === "error") {
        return loaded;
      }
      const { ctx, view } = loaded;
      if (!view?.window || !view.browser) {
        return missing();
      }
      const { window, browser } = view;
      return await runProviderResult(
        { operation: "lease", instanceId: view.profile.instanceId },
        signal,
        async () => {
          const found = await lookupWindowSession(
            "lease",
            view.profile,
            window,
            signal,
          );
          if (found.kind === "error") {
            return found;
          }
          const session = found.value;
          const checked = isLiveBrowserSession(session)
            ? await checkNativeWindow(
                "lease",
                browserUseNativeConnection(session),
                window,
                signal,
              )
            : null;
          if (checked?.kind === "error") {
            return checked;
          }
          if (!session || !checked?.value) {
            await set(reconcileBrowsers$, ctx.owner, signal);
            return unavailable();
          }
          const result = await set(
            controlBrowserOwner$,
            ctx.owner,
            {
              kind: "renew",
              instanceId: view.profile.instanceId,
              primaryWindowId: window.primaryWindowId,
            },
            signal,
          );
          if (result.outcome !== "accepted" || !result.window) {
            return unavailable();
          }
          return {
            kind: "ok",
            value: await set(
              presentBrowserWithScreenshot$,
              {
                owner: ctx.owner,
                meta: browser,
                profile: view.profile,
                window: { ...window, expiresAt: result.window.expiresAt },
                session,
                includeLiveUrl: ctx.input.includeLiveUrl,
              },
              signal,
            ),
          };
        },
      );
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
      return await runProviderResult(
        { operation: "restart", instanceId },
        signal,
        async () => {
          const stopped = await provider(
            set(stopBrowserForRestart$, ctx.owner, instanceId, signal),
            signal,
          );
          return stopped ? { kind: "ok", value: { ok: true } } : unavailable();
        },
      );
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
      const loaded = await set(loadContextAndView$, context$, view$, signal);
      if (loaded.kind === "error") {
        return loaded;
      }
      const { ctx, view } = loaded;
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
      const aspectRatio = ctx.input.aspectRatio;
      return await runProviderResult(
        { operation: "resize", instanceId: view.profile.instanceId },
        signal,
        async () => {
          const session = await findActiveBrowserSession(view.profile, signal);
          if (!isLiveBrowserSession(session)) {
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
              ...browserChatWindowColumns(windows),
              screenshotObjectKey: windows.screenshotObjectKey,
              screenshotUrl: windows.screenshotUrl,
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
            value: await set(
              presentBrowserWithScreenshot$,
              {
                owner: ctx.owner,
                meta: {
                  ...browser,
                  screenshotObjectKey: currentWindow.screenshotObjectKey,
                  screenshotUrl: currentWindow.screenshotUrl,
                },
                profile: view.profile,
                window: browserChatWindow(currentWindow),
                session,
                includeLiveUrl: ctx.input.includeLiveUrl,
              },
              signal,
            ),
          };
        },
      );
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

function browserTakeOver(context$: ReturnType<typeof browserContext>) {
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
      const { chatThreadId, orgId, userId } = ctx.owner;
      const [run] = await get(db$)
        .select(runnerControlRunFields())
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.chatThreadId, chatThreadId),
            eq(activeAgentRuns.orgId, orgId),
            eq(activeAgentRuns.userId, userId),
            isNotNull(activeAgentRuns.triggerSource),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (run) {
        const inserted = await set(
          persistRunReminder$,
          {
            candidate: { chatThreadId, runId: run.runId },
            eventId: crypto.randomUUID(),
            createdAt: nowDate(),
            includePending: true,
            message:
              "The user has taken over the browser. Do not use it until the user hands it back. You may continue other work.",
          },
          signal,
        );
        signal.throwIfAborted();
        if (inserted) {
          await requireRunnerControl(
            [run],
            { path: "runs/active-input" },
            signal,
          );
        }
      }
      return { kind: "ok", value: {} };
    },
  );
}

function browserClose(
  context$: ReturnType<typeof browserContext>,
  view$: ReturnType<typeof browserView>,
) {
  return command(
    async (
      { set },
      signal: AbortSignal,
    ): Promise<Result<Record<string, never>>> => {
      const loaded = await set(loadContextAndView$, context$, view$, signal);
      if (loaded.kind === "error") {
        return loaded;
      }
      const { ctx, view } = loaded;
      if (
        !view?.window ||
        !view.browser ||
        view.profile.status !== "active" ||
        !view.profile.providerSessionId
      ) {
        return { kind: "ok", value: {} };
      }
      const { window, browser } = view;
      const providerSessionId = view.profile.providerSessionId;
      return await runProviderResult(
        { operation: "close", instanceId: view.profile.instanceId },
        signal,
        async () => {
          const session = await findActiveBrowserSession(view.profile, signal);
          if (isLiveBrowserSession(session)) {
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
        },
      );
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
    return await runProviderResult(
      {
        operation: "viewer",
        instanceId:
          result.value.browser.status === "active"
            ? result.value.browser.window.instanceId
            : undefined,
      },
      signal,
      async () => {
        return await set(
          confirmBrowserViewer$,
          ctx.owner,
          result.value,
          signal,
        );
      },
    );
  });
  return {
    present$: browserPresent(context$, view$),
    open$,
    restart$: browserRestart(context$),
    lease$: browserLease(context$, view$),
    resize$: browserResize(context$, view$),
    takeOver$: browserTakeOver(context$),
    close$: browserClose(context$, view$),
  };
}
