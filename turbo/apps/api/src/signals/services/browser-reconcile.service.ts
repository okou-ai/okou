import { browserOwnerProfiles as profiles } from "@okouai/db/schema/browser-owner";
import { browserChatSessions as windows } from "@okouai/db/schema/browser-chat-session";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { browserSessionScreenshotDeletions } from "@okouai/db/schema/browser-screenshot-deletion";
import { command } from "ccstate";
import {
  BrowserBridgeError,
  CdpConnectionError,
} from "@okouai/browser-extension-client";
import {
  browserChatWindow,
  browserChatWindowColumns,
  clearedBrowserWindowValues,
  type BrowserChatWindow,
} from "./browser-chat-session";
import {
  and,
  eq,
  exists,
  gt,
  inArray,
  isNotNull,
  isNull,
  lte,
  not,
  notExists,
  or,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { ZodError } from "zod";
import { isForeignKeyViolation, safeSqlStateCode } from "../../lib/pg-errors";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { mapConcurrent } from "../../lib/map-concurrent";
import { now, nowDate } from "../../lib/time";
import {
  authorityStillCurrent,
  type BrowserPublicAuthority,
} from "./browser-owner.service";
import { db$, writeDb$ } from "../external/db";
import { publishBrowserSessionChangedSafely$ } from "../external/realtime";
import { joinAll, settleIncludingAbort } from "../utils";
import {
  BrowserUseCdpCommandError,
  BrowserUseProviderError,
  BrowserUseWindowHealthError,
  BrowserUseWindowHealthTimeoutError,
  browserUseWindowsExist,
  browserUseNativeConnection,
  tryCloseBrowserUseWindow,
  findBrowserUseSession,
  findBrowserUseSessionByInstance,
  stopBrowserUseSessionForCleanup,
  type BrowserUseNativeConnection,
  type BrowserUseSession,
  type BrowserUseWindowHealth,
} from "./browser-use.service";
import {
  captureBrowserSnapshot$,
  browserLifetime,
  browserSnapshotPublication,
} from "./browser-snapshot.service";
import { publishBrowserRunnerInvalidation$ } from "./remote-runtime-wakeup.service";

const BATCH_SIZE = 20;
// Workers allows at most 6 simultaneous open outbound connections per
// invocation (shared across Hyperdrive pg.Pool sockets, fetch, and WebSockets).
// Cron startup's 3-way joinAll can keep up to 3 idle pg sockets open for 5 s,
// so capping per-instance probes at 2 keeps peak outbound connections <= 5.
const INSTANCE_IO_CONCURRENCY = 2;
const LIVE_HEALTH_SWEEP_BUDGET_MS = 15_000;
const L = logger("BrowserReconcile");
type Profile = typeof profiles.$inferSelect;
type Window = BrowserChatWindow;
interface Owner {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId?: string;
  // Open can retire its previous window before publishing the new one.
  readonly operationId?: string;
}
interface Candidate {
  readonly profile: Profile;
  readonly window: Window;
  readonly threadId: string | null;
  readonly operationId?: string;
}

interface RetirementProgress {
  phase:
    | "read-window"
    | "find-provider"
    | "check-native-window"
    | "mark-provider-gone"
    | "record-healthy-window"
    | "prepare-snapshot"
    | "claim-retirement"
    | "close-native-window"
    | "release-window"
    | "publish-window-change";
}

const RETIREMENT_PROVIDER_ERROR_CODES = Object.freeze([
  "BROWSER_USE_NOT_CONFIGURED",
  "BROWSER_USE_AUTH_ERROR",
  "BROWSER_USE_CAPACITY",
  "BROWSER_USE_ERROR",
  "BROWSER_USE_INVALID_RESPONSE",
  "BROWSER_USE_OUTPUT_TOO_LARGE",
  "BROWSER_USE_TIMEOUT",
]);

const NATIVE_HEALTH_ERROR_CLASSES = [
  [CdpConnectionError, "CdpConnectionError"],
  [BrowserBridgeError, "BrowserBridgeError"],
  [ZodError, "ZodError"],
  [DOMException, "DOMException"],
  [TypeError, "TypeError"],
  [SyntaxError, "SyntaxError"],
  [RangeError, "RangeError"],
] as const;

/** Class names are fixed labels, never arbitrary provider-controlled names. */
function nativeHealthErrorClass(error: unknown) {
  for (const [ErrorType, label] of NATIVE_HEALTH_ERROR_CLASSES) {
    if (error instanceof ErrorType) {
      return label;
    }
  }
  return error instanceof Error ? "Error" : "unknown";
}

function nativeConnectionFailure(error: unknown) {
  const connection =
    error instanceof CdpConnectionError
      ? error.connection
      : error instanceof BrowserBridgeError
        ? error.diagnostics.connection
        : undefined;
  if (!connection) {
    return undefined;
  }
  return {
    socketSource: connection.source,
    socketPhase: connection.phase,
    socketReadyState: connection.ready_state,
    ...(connection.code !== undefined ? { closeCode: connection.code } : {}),
    ...(connection.was_clean !== undefined
      ? { wasClean: connection.was_clean }
      : {}),
  };
}

/** Never pass provider messages, validation input or SQL to the logger. */
function browserWindowFailure(error: unknown) {
  if (error instanceof BrowserUseWindowHealthError) {
    return {
      errorKind:
        error.phase === "validation"
          ? ("validation" as const)
          : ("transport" as const),
      nativePhase: error.phase,
      errorClass: nativeHealthErrorClass(error.cause),
      ...nativeConnectionFailure(error.cause),
    };
  }
  const connection = nativeConnectionFailure(error);
  if (connection) {
    return {
      errorKind: "transport" as const,
      errorClass: nativeHealthErrorClass(error),
      ...connection,
    };
  }
  const sqlState = safeSqlStateCode(error);
  if (sqlState) {
    return { errorKind: "database" as const, errorCode: sqlState };
  }
  if (error instanceof BrowserUseProviderError) {
    const { upstreamHttpStatus } = error;
    return {
      errorKind: "provider" as const,
      mappedHttpStatus: error.status,
      ...(upstreamHttpStatus === undefined ? {} : { upstreamHttpStatus }),
      ...(error instanceof BrowserUseWindowHealthTimeoutError
        ? { nativePhase: error.phase }
        : {}),
      ...(RETIREMENT_PROVIDER_ERROR_CODES.includes(error.code)
        ? { errorCode: error.code }
        : {}),
    };
  }
  if (error instanceof BrowserUseCdpCommandError) {
    return {
      errorKind: "cdp" as const,
      ...(typeof error.code === "number" && Number.isSafeInteger(error.code)
        ? { errorCode: error.code }
        : {}),
    };
  }
  if (error instanceof DOMException && error.name === "TimeoutError") {
    return { errorKind: "timeout" as const };
  }
  return {
    errorKind:
      error instanceof Error ? ("error" as const) : ("unknown" as const),
  };
}

type BrowserWindowFailure = ReturnType<typeof browserWindowFailure>;
type SharedProbePhase = "find-provider" | "check-native-window";
interface SharedProbeFailure {
  readonly phase: SharedProbePhase;
  readonly primaryWindowId: number;
  readonly failure: BrowserWindowFailure;
}
interface InstanceCandidateGroup {
  readonly profile: Profile;
  readonly due: readonly Candidate[];
  readonly live: readonly Candidate[];
}

function isSharedProbePhase(
  phase: RetirementProgress["phase"],
): phase is SharedProbePhase {
  return phase === "find-provider" || phase === "check-native-window";
}

function isTransientBackgroundProbeFailure(
  failure: BrowserWindowFailure,
): boolean {
  if (failure.errorKind === "transport" || failure.errorKind === "timeout") {
    return true;
  }
  if (failure.errorKind !== "provider") {
    return false;
  }
  return (
    failure.errorCode === "BROWSER_USE_TIMEOUT" ||
    (failure.upstreamHttpStatus !== undefined &&
      failure.upstreamHttpStatus >= 500)
  );
}

function logSharedProbeFailures(
  instanceId: string,
  checkedWindowCount: number,
  background: boolean,
  failures: readonly SharedProbeFailure[],
): void {
  const grouped = new Map<
    string,
    {
      readonly phase: SharedProbePhase;
      readonly failure: BrowserWindowFailure;
      readonly windowIds: number[];
    }
  >();
  for (const entry of failures) {
    const key = JSON.stringify({ phase: entry.phase, ...entry.failure });
    const existing = grouped.get(key);
    if (existing) {
      existing.windowIds.push(entry.primaryWindowId);
    } else {
      grouped.set(key, {
        phase: entry.phase,
        failure: entry.failure,
        windowIds: [entry.primaryWindowId],
      });
    }
  }
  for (const { phase, failure, windowIds } of grouped.values()) {
    const fields = {
      instanceId,
      ...(windowIds.length === 1 ? { primaryWindowId: windowIds[0] } : {}),
      affectedWindowCount: windowIds.length,
      checkedWindowCount,
      phase,
      ...failure,
    };
    if (background && isTransientBackgroundProbeFailure(failure)) {
      L.debug("Browser window reconciliation failed", fields);
    } else {
      L.warn("Browser window reconciliation failed", fields);
    }
  }
}

async function lookupBrowserProviderSession(
  profile: Profile,
  signal: AbortSignal,
): Promise<ProviderObservation> {
  const found = await settleIncludingAbort(async () => {
    if (!profile.providerSessionId) {
      throw new Error("A shared Browser window has no provider session");
    }
    return await findBrowserUseSession(profile.providerSessionId, signal);
  });
  signal.throwIfAborted();
  return found;
}

function ownerScope(owner: Owner | null) {
  return owner
    ? and(eq(profiles.orgId, owner.orgId), eq(profiles.userId, owner.userId))
    : undefined;
}

function openNeedsReclamation(owner: Owner | null) {
  if (!owner?.chatThreadId) {
    return undefined;
  }
  // A healthy chat must not wait for a sibling's failed capture or close.
  const current = alias(windows, "requested_browser_window");
  const at = nowDate();
  return notExists(
    new QueryBuilder()
      .select({ id: current.chatThreadId })
      .from(current)
      .where(
        and(
          eq(current.chatThreadId, owner.chatThreadId),
          eq(current.instanceId, profiles.instanceId),
          eq(current.state, "active"),
          gt(current.expiresAt, at),
          eq(profiles.status, "active"),
          gt(profiles.timeoutAt, at),
        ),
      ),
  );
}

function exactProfile(profile: Profile) {
  return and(
    eq(profiles.id, profile.id),
    eq(profiles.orgId, profile.orgId),
    eq(profiles.userId, profile.userId),
    eq(profiles.instanceId, profile.instanceId),
    profile.providerSessionId === null
      ? isNull(profiles.providerSessionId)
      : eq(profiles.providerSessionId, profile.providerSessionId),
  );
}

function exactProfileExists(profile: Profile, expiredAt?: Date) {
  return exists(
    new QueryBuilder()
      .select({ id: profiles.id })
      .from(profiles)
      .where(
        and(
          exactProfile(profile),
          expiredAt ? lte(profiles.timeoutAt, expiredAt) : undefined,
        ),
      ),
  );
}

function orphanedWindow() {
  return notExists(
    new QueryBuilder()
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(eq(chatThreads.id, windows.chatThreadId)),
  );
}

function noWindows(state?: Window["state"]) {
  return notExists(
    new QueryBuilder()
      .select({ id: windows.chatThreadId })
      .from(windows)
      .where(
        and(
          eq(windows.instanceId, profiles.instanceId),
          state ? eq(windows.state, state) : undefined,
        ),
      ),
  );
}

function needsWindowRetirement(
  profile: Profile,
  window: Window,
  threadId: string | null,
  at: Date,
) {
  return (
    window.state === "closing" ||
    threadId === null ||
    window.expiresAt <= at ||
    profile.timeoutAt <= at
  );
}

type BrowserWindowObservation =
  | {
      readonly kind: "gone";
    }
  | { readonly kind: "healthy"; readonly observedAt: Date }
  | { readonly kind: "unobserved" }
  | {
      readonly kind: "retire";
      readonly connection: BrowserUseNativeConnection | null;
      readonly nativeMissing: boolean;
    };

type ProviderObservation =
  | { readonly ok: true; readonly value: BrowserUseSession | null }
  | { readonly ok: false; readonly error: unknown };
interface WindowObservation {
  readonly provider: ProviderObservation;
  readonly health?: BrowserUseWindowHealth;
}

/** Captured IO never overrides current expiry or exact binding authority. */
function observeBrowserWindow(
  target: Candidate,
  observation: WindowObservation,
  progress: RetirementProgress,
): BrowserWindowObservation {
  const { profile, window } = target;
  progress.phase = "find-provider";
  if (!profile.providerSessionId) {
    throw new Error("A shared Browser window has no provider session");
  }
  const found = observation.provider;
  const retirementDue = needsWindowRetirement(
    profile,
    window,
    target.threadId,
    nowDate(),
  );
  if (!found.ok) {
    if (!retirementDue) {
      throw found.error;
    }
    return { kind: "retire", connection: null, nativeMissing: false };
  }
  const provider = found.value;
  if (!provider || provider.status === "stopped") {
    return {
      kind: "gone",
    };
  }
  if (!provider.cdpUrl) {
    if (retirementDue) {
      return { kind: "retire", connection: null, nativeMissing: false };
    }
    throw new BrowserUseProviderError(
      502,
      "BROWSER_USE_INVALID_RESPONSE",
      "The active Browser has no native connection",
    );
  }
  const connection = browserUseNativeConnection(provider);
  if (retirementDue) {
    return {
      kind: "retire",
      connection,
      nativeMissing:
        observation.health?.ok === true && !observation.health.value,
    };
  }
  progress.phase = "check-native-window";
  const health = observation.health;
  // A selected due window may have been renewed before its exact binding read.
  // It has no positive native observation and must remain live for a later sweep.
  if (!health) {
    return { kind: "unobserved" };
  }
  if (!health.ok) {
    throw health.error;
  }
  if (health.value) {
    return { kind: "healthy", observedAt: health.observedAt };
  }
  return {
    kind: "retire",
    connection,
    nativeMissing: true,
  };
}

const claimBrowserWindowRetirement$ = command(
  async (
    { set },
    target: Candidate & {
      readonly connection: BrowserUseNativeConnection | null;
      readonly nativeMissing: boolean;
    },
    progress: RetirementProgress,
    signal: AbortSignal,
  ): Promise<Window | null> => {
    const { profile, window: current, connection, nativeMissing } = target;
    const owner = {
      orgId: profile.orgId,
      userId: profile.userId,
      chatThreadId: current.chatThreadId,
    };
    const identity = browserLifetime(owner, profile, current);
    const db = set(writeDb$);
    progress.phase = "prepare-snapshot";
    const capture =
      !nativeMissing && target.threadId !== null && connection !== null
        ? await set(
            captureBrowserSnapshot$,
            { owner, window: current, ...connection, purpose: "retirement" },
            signal,
          )
        : null;
    signal.throwIfAborted();
    const at = nowDate();
    const instanceExpired = exactProfileExists(profile, at);
    // Claim retirement and publish recovery in one UPDATE of this chat row.
    progress.phase = "claim-retirement";
    const [closing] = await db
      .update(windows)
      .set({
        state: "closing",
        updatedAt: at,
        ...(capture ? browserSnapshotPublication(capture).set : {}),
      })
      .where(
        and(
          identity,
          eq(windows.state, "active"),
          or(
            lte(windows.expiresAt, at),
            instanceExpired,
            orphanedWindow(),
            nativeMissing ? eq(windows.state, "active") : undefined,
          ),
        ),
      )
      .returning({
        ...browserChatWindowColumns(windows),
        threadDeleted: orphanedWindow().mapWith(pgBooleanDecoder),
      });
    signal.throwIfAborted();
    if (!closing) {
      return null;
    }
    if (!closing.threadDeleted) {
      await set(
        publishBrowserRunnerInvalidation$,
        { ...owner, instanceId: profile.instanceId },
        signal,
      );
    }
    return browserChatWindow(closing);
  },
);

const markBrowserProviderGone$ = command(
  async ({ set }, profile: Profile, signal: AbortSignal): Promise<boolean> => {
    // Preserve accepted snapshots; the provider confirms no live native state.
    const affected = await set(writeDb$)
      .update(windows)
      .set({ state: "closing", updatedAt: nowDate() })
      .where(
        and(
          eq(windows.instanceId, profile.instanceId),
          eq(windows.state, "active"),
          exactProfileExists(profile),
        ),
      );
    signal.throwIfAborted();
    if (!affected.rowCount) {
      return false;
    }
    await set(
      publishBrowserRunnerInvalidation$,
      {
        orgId: profile.orgId,
        userId: profile.userId,
        instanceId: profile.instanceId,
      },
      signal,
    );
    return true;
  },
);

type WindowReconciliation = "released" | "provider-gone" | "unchanged";

const retireBrowserWindow$ = command(
  async (
    { get, set },
    target: Candidate,
    observation: WindowObservation,
    progress: RetirementProgress,
    signal: AbortSignal,
  ): Promise<WindowReconciliation> => {
    const { profile } = target;
    const owner = {
      orgId: profile.orgId,
      userId: profile.userId,
      chatThreadId: target.window.chatThreadId,
      instanceId: profile.instanceId,
    };
    const identity = browserLifetime(owner, profile, target.window);
    progress.phase = "read-window";
    const [currentRow] = await get(db$)
      .select(browserChatWindowColumns(windows))
      .from(windows)
      .where(identity)
      .limit(1);
    signal.throwIfAborted();
    let current = currentRow ? browserChatWindow(currentRow) : null;
    if (!current) {
      return "unchanged";
    }
    const observed = observeBrowserWindow(
      { ...target, window: current },
      observation,
      progress,
    );
    if (observed.kind === "unobserved") {
      return "unchanged";
    }
    if (observed.kind === "gone") {
      progress.phase = "mark-provider-gone";
      const changed = await set(markBrowserProviderGone$, profile, signal);
      return changed ? "provider-gone" : "unchanged";
    }
    if (observed.kind === "healthy") {
      // Rotate healthy observations as well as failures in the bounded sweep.
      progress.phase = "record-healthy-window";
      await set(writeDb$)
        .update(windows)
        .set({ updatedAt: observed.observedAt })
        .where(identity);
      signal.throwIfAborted();
      return "unchanged";
    }
    const { connection, nativeMissing } = observed;
    if (current.state === "active") {
      const closing = await set(
        claimBrowserWindowRetirement$,
        { ...target, window: current, connection, nativeMissing },
        progress,
        signal,
      );
      signal.throwIfAborted();
      if (!closing) {
        return "unchanged";
      }
      current = closing;
    } else if (target.threadId !== null) {
      // Notify before release so a replacement window on the same instance cannot race it.
      await set(publishBrowserRunnerInvalidation$, owner, signal);
    }
    if (connection && !nativeMissing) {
      progress.phase = "close-native-window";
      await tryCloseBrowserUseWindow(
        connection,
        current.primaryWindowId,
        signal,
      );
    }
    // Recovery uses only an accepted snapshot, even if fresh capture failed.
    progress.phase = "release-window";
    const closed = await set(writeDb$)
      .update(windows)
      .set(clearedBrowserWindowValues(nowDate()))
      .where(and(identity, eq(windows.state, "closing")));
    signal.throwIfAborted();
    if (!closed.rowCount) {
      return "unchanged";
    }
    if (target.threadId !== null) {
      progress.phase = "publish-window-change";
      await set(publishBrowserSessionChangedSafely$, profile, {
        threadId: current.chatThreadId,
        ...(target.operationId ? { operationId: target.operationId } : {}),
      });
      signal.throwIfAborted();
    }
    return "released";
  },
);

const stopEmptyBrowser$ = command(
  async (
    { set },
    {
      candidate,
      skipActiveClaimInvalidation,
    }: {
      readonly candidate: Profile;
      readonly skipActiveClaimInvalidation?: boolean;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    if (candidate.status === "active") {
      // The existing active-instance FK also protects a concurrent admission
      // invisible to this statement's initial no-active-window snapshot.
      const claim = await settleIncludingAbort(
        db
          .update(profiles)
          .set({ status: "stopping", updatedAt: nowDate() })
          .where(
            and(
              exactProfile(candidate),
              eq(profiles.status, "active"),
              noWindows("active"),
            ),
          ),
      );
      signal.throwIfAborted();
      if (!claim.ok) {
        if (isForeignKeyViolation(claim.error)) {
          return false;
        }
        throw claim.error;
      }
      if ((claim.value.rowCount ?? 0) === 0) {
        return false;
      }
      if (!skipActiveClaimInvalidation) {
        await set(
          publishBrowserRunnerInvalidation$,
          {
            orgId: candidate.orgId,
            userId: candidate.userId,
            instanceId: candidate.instanceId,
          },
          signal,
        );
      }
    }
    if (!candidate.providerSessionId) {
      throw new Error("A shared Browser stop has no provider session");
    }
    const provider = await findBrowserUseSession(
      candidate.providerSessionId,
      signal,
    );
    if (provider?.status === "active") {
      await stopBrowserUseSessionForCleanup(
        candidate.providerSessionId,
        signal,
      );
      // HTTP success (including an accepted stop) is not stop acknowledgement.
      const confirmed = await findBrowserUseSession(
        candidate.providerSessionId,
        signal,
      );
      if (confirmed && confirmed.status !== "stopped") {
        throw new Error("Browser provider stop is not confirmed");
      }
    }
    const stopped = db.$with("stopped_browser").as(
      db
        .update(profiles)
        .set({
          status: "stopped",
          browserExtensionId: null,
          updatedAt: nowDate(),
        })
        .where(
          and(
            exactProfile(candidate),
            eq(profiles.status, "stopping"),
            noWindows("active"),
          ),
        )
        .returning({ id: profiles.id, instanceId: profiles.instanceId }),
    );
    const closed = db.$with("closed_browser_windows").as(
      db
        .update(windows)
        .set(clearedBrowserWindowValues(nowDate()))
        .where(
          and(
            eq(windows.instanceId, candidate.instanceId),
            eq(windows.state, "closing"),
            exists(new QueryBuilder().select({ id: stopped.id }).from(stopped)),
          ),
        )
        .returning({ chatThreadId: windows.chatThreadId }),
    );
    const [confirmed] = await db.with(stopped, closed).select().from(stopped);
    signal.throwIfAborted();
    return confirmed !== undefined;
  },
);

export const stopBrowserForRestart$ = command(
  async (
    { set },
    owner: BrowserPublicAuthority,
    instanceId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const now = nowDate();
    // Claim the instance and its windows together. The active-instance FK
    // rolls back the claim if an in-flight admission wins the race.
    const stopping = db.$with("restart_stopping").as(
      db
        .update(profiles)
        .set({ status: "stopping", updatedAt: now })
        .where(
          and(
            eq(profiles.orgId, owner.orgId),
            eq(profiles.userId, owner.userId),
            eq(profiles.instanceId, instanceId),
            eq(profiles.status, "active"),
            authorityStillCurrent(owner),
          ),
        )
        .returning(),
    );
    const closing = db.$with("restart_closing").as(
      db
        .update(windows)
        .set({ state: "closing", updatedAt: now })
        .where(
          and(
            eq(windows.instanceId, instanceId),
            eq(windows.state, "active"),
            exists(db.select({ id: stopping.id }).from(stopping)),
          ),
        )
        .returning({
          chatThreadId: windows.chatThreadId,
          instanceId: windows.instanceId,
        }),
    );
    const claim = await settleIncludingAbort(
      db
        .with(stopping, closing)
        .select()
        .from(stopping)
        .leftJoin(closing, eq(stopping.instanceId, closing.instanceId)),
    );
    signal.throwIfAborted();
    if (!claim.ok) {
      if (
        isForeignKeyViolation(
          claim.error,
          "browser_chat_sessions_active_instance_fk",
        )
      ) {
        return false;
      }
      throw claim.error;
    }
    const [first] = claim.value;
    if (!first) {
      return false;
    }
    await set(
      publishBrowserRunnerInvalidation$,
      { orgId: owner.orgId, userId: owner.userId, instanceId },
      signal,
    );
    const [stopped] = await joinAll([
      set(stopEmptyBrowser$, { candidate: first.restart_stopping }, signal),
      joinAll(
        claim.value.flatMap(({ restart_closing: window }) => {
          return window
            ? [
                set(publishBrowserSessionChangedSafely$, owner, {
                  threadId: window.chatThreadId,
                }),
              ]
            : [];
        }),
      ),
    ]);
    signal.throwIfAborted();
    return stopped;
  },
);

const recoverBrowserCreations$ = command(
  async ({ get, set }, owner: Owner | null, signal: AbortSignal) => {
    let errors = 0;
    let stopped = 0;
    const creating = await get(db$)
      .select()
      .from(profiles)
      .where(
        and(
          ownerScope(owner),
          eq(profiles.status, "creating"),
          lte(profiles.creationExpiresAt, nowDate()),
        ),
      )
      .orderBy(profiles.updatedAt)
      .limit(BATCH_SIZE);
    signal.throwIfAborted();
    for (const candidate of creating) {
      const recoveryWork = (async () => {
        const providerSessionId = await findBrowserUseSessionByInstance(
          candidate.instanceId,
          signal,
        );
        if (!providerSessionId) {
          // A lost/unfinished POST and a POST never issued remain indistinguishable.
          // A local timeout or empty provider list cannot authorize replacement.
          return;
        }
        const [bound] = await set(writeDb$)
          .update(profiles)
          .set({ providerSessionId, status: "stopping", updatedAt: nowDate() })
          .where(
            and(
              exactProfile(candidate),
              eq(profiles.status, "creating"),
              noWindows(),
            ),
          )
          .returning();
        signal.throwIfAborted();
        if (bound) {
          stopped += (await set(
            stopEmptyBrowser$,
            { candidate: bound },
            signal,
          ))
            ? 1
            : 0;
        }
      })();
      const recovered = await settleIncludingAbort(recoveryWork);
      signal.throwIfAborted();
      if (!recovered.ok) {
        errors += 1;
        L.warn("Browser creation could not be reconciled", {
          instanceId: candidate.instanceId,
        });
      }
      await set(writeDb$)
        .update(profiles)
        .set({ updatedAt: nowDate() })
        .where(and(exactProfile(candidate), eq(profiles.status, "creating")));
      signal.throwIfAborted();
    }

    return { checked: creating.length, stopped, errors };
  },
);

type ReconcileBrowserWindowResult =
  | { readonly outcome: WindowReconciliation }
  | {
      readonly outcome: "failed";
      readonly sharedProbeFailure?: SharedProbeFailure;
    };

const reconcileBrowserWindow$ = command(
  async (
    { set },
    row: Candidate,
    observation: WindowObservation,
    deferSharedProbeLog: boolean,
    signal: AbortSignal,
  ): Promise<ReconcileBrowserWindowResult> => {
    const progress: RetirementProgress = { phase: "read-window" };
    const result = await settleIncludingAbort(
      set(retireBrowserWindow$, row, observation, progress, signal),
    );
    signal.throwIfAborted();
    if (result.ok) {
      return { outcome: result.value };
    }
    const failure = browserWindowFailure(result.error);
    const sharedProbeFailure =
      deferSharedProbeLog && isSharedProbePhase(progress.phase)
        ? {
            phase: progress.phase,
            primaryWindowId: row.window.primaryWindowId,
            failure,
          }
        : undefined;
    if (!sharedProbeFailure) {
      // Preserve the original failure even if timestamp rotation also fails.
      L.warn("Browser window reconciliation failed", {
        instanceId: row.profile.instanceId,
        primaryWindowId: row.window.primaryWindowId,
        phase: progress.phase,
        ...failure,
      });
    }
    const rotated = await settleIncludingAbort(
      set(writeDb$)
        .update(windows)
        .set({ updatedAt: nowDate() })
        .where(
          and(
            browserLifetime(
              {
                orgId: row.profile.orgId,
                userId: row.profile.userId,
                chatThreadId: row.window.chatThreadId,
              },
              row.profile,
              row.window,
            ),
            inArray(windows.state, ["active", "closing"]),
          ),
        ),
    );
    signal.throwIfAborted();
    if (!rotated.ok) {
      if (sharedProbeFailure) {
        L.warn("Browser window reconciliation failed", {
          instanceId: row.profile.instanceId,
          primaryWindowId: row.window.primaryWindowId,
          phase: sharedProbeFailure.phase,
          ...sharedProbeFailure.failure,
        });
      }
      throw rotated.error;
    }
    return { outcome: "failed", sharedProbeFailure };
  },
);

function groupBrowserCandidatesByInstance(
  rows: readonly Candidate[],
  observedAt: Date,
): readonly InstanceCandidateGroup[] {
  const groupedRows = new Map<string, Candidate[]>();
  for (const row of rows) {
    const group = groupedRows.get(row.profile.instanceId) ?? [];
    group.push(row);
    groupedRows.set(row.profile.instanceId, group);
  }
  const instanceGroups: InstanceCandidateGroup[] = [];
  for (const group of groupedRows.values()) {
    const [first] = group;
    if (!first) {
      throw new Error("A Browser reconciliation group has no instance");
    }
    const due: Candidate[] = [];
    const live: Candidate[] = [];
    for (const row of group) {
      (needsWindowRetirement(row.profile, row.window, row.threadId, observedAt)
        ? due
        : live
      ).push(row);
    }
    instanceGroups.push({ profile: first.profile, due, live });
  }
  return instanceGroups;
}

async function probeLiveBrowserInstances(
  liveGroups: readonly InstanceCandidateGroup[],
  dueProviderByInstance: ReadonlyMap<string, ProviderObservation>,
  background: boolean,
  signal: AbortSignal,
) {
  const liveSweepStartedAt = now();
  const probes = await mapConcurrent(
    liveGroups,
    INSTANCE_IO_CONCURRENCY,
    async (group) => {
      if (
        background &&
        now() - liveSweepStartedAt >= LIVE_HEALTH_SWEEP_BUDGET_MS
      ) {
        return null;
      }
      const found =
        dueProviderByInstance.get(group.profile.instanceId) ??
        (await lookupBrowserProviderSession(group.profile, signal));
      signal.throwIfAborted();
      const provider = found.ok ? found.value : null;
      if (
        background &&
        provider?.status === "active" &&
        provider.cdpUrl &&
        now() - liveSweepStartedAt >= LIVE_HEALTH_SWEEP_BUDGET_MS
      ) {
        return null;
      }
      const checks =
        provider?.status === "active" && provider.cdpUrl
          ? await browserUseWindowsExist(
              browserUseNativeConnection(provider),
              group.live.map((row) => {
                return row.window.primaryWindowId;
              }),
              signal,
            )
          : new Map<number, BrowserUseWindowHealth>();
      signal.throwIfAborted();
      return { group, found, checks };
    },
  );
  signal.throwIfAborted();
  return probes;
}

const reconcileBrowserCandidates$ = command(
  async (
    { set },
    rows: readonly Candidate[],
    background: boolean,
    signal: AbortSignal,
  ) => {
    const closedInstances = new Set<string>();
    const invalidatedInstances = new Set<string>();
    let checked = 0;
    let errors = 0;
    async function reconcile(
      row: Candidate,
      observation: WindowObservation,
      deferSharedProbeLog: boolean,
    ): Promise<SharedProbeFailure | undefined> {
      const result = await set(
        reconcileBrowserWindow$,
        row,
        observation,
        deferSharedProbeLog,
        signal,
      );
      signal.throwIfAborted();
      checked += 1;
      if (result.outcome === "released") {
        closedInstances.add(row.profile.instanceId);
      } else if (result.outcome === "provider-gone") {
        invalidatedInstances.add(row.profile.instanceId);
      } else if (result.outcome === "failed") {
        errors += 1;
        return result.sharedProbeFailure;
      }
      return undefined;
    }
    const instanceGroups = groupBrowserCandidatesByInstance(rows, nowDate());
    const dueGroups = instanceGroups.filter((group) => {
      return group.due.length > 0;
    });
    const dueProviderByInstance = new Map<string, ProviderObservation>();
    if (dueGroups.length > 0) {
      const dueLookups = await mapConcurrent(
        dueGroups,
        INSTANCE_IO_CONCURRENCY,
        async (group) => {
          return {
            instanceId: group.profile.instanceId,
            found: await lookupBrowserProviderSession(group.profile, signal),
          };
        },
      );
      signal.throwIfAborted();
      for (const { instanceId, found } of dueLookups) {
        dueProviderByInstance.set(instanceId, found);
      }
      // Independent expiry gets its own cleanup before any live health wait.
      for (const group of dueGroups) {
        const found = dueProviderByInstance.get(group.profile.instanceId);
        if (!found) {
          throw new Error("A due Browser reconciliation lookup is missing");
        }
        for (const row of group.due) {
          await reconcile(row, { provider: found }, false);
        }
      }
    }
    const liveGroups = instanceGroups.filter((group) => {
      return group.live.length > 0;
    });
    if (liveGroups.length > 0) {
      const liveProbes = await probeLiveBrowserInstances(
        liveGroups,
        dueProviderByInstance,
        background,
        signal,
      );
      signal.throwIfAborted();
      // The shared health wires have closed before snapshot/retirement IO begins.
      for (const probe of liveProbes) {
        if (!probe) {
          continue;
        }
        const sharedProbeFailures: SharedProbeFailure[] = [];
        const settled = await settleIncludingAbort(async () => {
          for (const row of probe.group.live) {
            const sharedFailure = await reconcile(
              row,
              {
                provider: probe.found,
                health: probe.checks.get(row.window.primaryWindowId),
              },
              true,
            );
            if (sharedFailure) {
              sharedProbeFailures.push(sharedFailure);
            }
          }
        });
        signal.throwIfAborted();
        if (sharedProbeFailures.length > 0) {
          logSharedProbeFailures(
            probe.group.profile.instanceId,
            probe.group.live.length,
            background,
            sharedProbeFailures,
          );
        }
        if (!settled.ok) {
          throw settled.error;
        }
      }
    }
    return {
      closedInstances: [...closedInstances],
      invalidatedInstances,
      checked,
      errors,
    };
  },
);

const reconcileBrowserWindows$ = command(
  async ({ get, set }, owner: Owner | null, signal: AbortSignal) => {
    const at = nowDate();
    const rows = await get(db$)
      .select({
        profile: profiles,
        window: browserChatWindowColumns(windows),
        threadId: chatThreads.id,
      })
      .from(windows)
      .innerJoin(profiles, eq(profiles.instanceId, windows.instanceId))
      .leftJoin(chatThreads, eq(chatThreads.id, windows.chatThreadId))
      .where(
        and(
          ownerScope(owner),
          owner?.chatThreadId
            ? or(
                and(
                  openNeedsReclamation(owner),
                  or(
                    eq(windows.state, "closing"),
                    lte(windows.expiresAt, at),
                    lte(profiles.timeoutAt, at),
                    isNull(chatThreads.id),
                  ),
                ),
                eq(windows.chatThreadId, owner.chatThreadId),
              )
            : undefined,
          // Stopping instances are handled by the HTTP stop below, including
          // their closing bindings. They do not need working CDP.
          eq(profiles.status, "active"),
        ),
      )
      .orderBy(windows.updatedAt)
      .limit(BATCH_SIZE);
    signal.throwIfAborted();
    const candidates = rows.map((row) => {
      const binding = browserChatWindow(row.window);
      if (!binding) {
        throw new Error("A bound Browser chat has no live window");
      }
      return { ...row, window: binding, operationId: owner?.operationId };
    });
    const reconciled = await set(
      reconcileBrowserCandidates$,
      candidates,
      owner === null,
      signal,
    );
    signal.throwIfAborted();
    let errors = reconciled.errors;
    const empty = await get(db$)
      .select()
      .from(profiles)
      .where(
        and(
          ownerScope(owner),
          isNotNull(profiles.providerSessionId),
          noWindows("active"),
          or(
            eq(profiles.status, "stopping"),
            and(
              eq(profiles.status, "active"),
              or(
                // Fresh setup keeps its deadline; final retirement stops immediately.
                lte(profiles.creationExpiresAt, nowDate()),
                inArray(profiles.instanceId, reconciled.closedInstances),
                exists(
                  new QueryBuilder()
                    .select({ id: windows.chatThreadId })
                    .from(windows)
                    .where(
                      and(
                        eq(windows.instanceId, profiles.instanceId),
                        eq(windows.state, "closing"),
                      ),
                    ),
                ),
              ),
            ),
          ),
        ),
      )
      .orderBy(profiles.updatedAt)
      .limit(BATCH_SIZE);
    signal.throwIfAborted();
    let stopped = 0;
    for (const candidate of empty) {
      const result = await settleIncludingAbort(
        set(
          stopEmptyBrowser$,
          {
            candidate,
            skipActiveClaimInvalidation: reconciled.invalidatedInstances.has(
              candidate.instanceId,
            ),
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (result.ok) {
        stopped += result.value ? 1 : 0;
      } else {
        errors += 1;
        await set(writeDb$)
          .update(profiles)
          .set({ updatedAt: nowDate() })
          .where(and(exactProfile(candidate), eq(profiles.status, "stopping")));
        signal.throwIfAborted();
        L.warn("Browser provider stop could not be confirmed", {
          instanceId: candidate.instanceId,
        });
      }
    }
    return {
      checked: reconciled.checked + empty.length,
      stopped,
      errors,
    };
  },
);

/** Retain recovery until the chat itself is deleted, then hand off its preview. */
const deleteOrphanedBrowserChats$ = command(
  async ({ set }, owner: Owner | null, signal: AbortSignal) => {
    const db = set(writeDb$);
    const scope = owner
      ? and(eq(windows.orgId, owner.orgId), eq(windows.userId, owner.userId))
      : undefined;
    const candidates = await db
      .select({ id: windows.chatThreadId })
      .from(windows)
      .where(and(scope, isNull(windows.instanceId)))
      .orderBy(windows.updatedAt, windows.chatThreadId)
      .limit(BATCH_SIZE);
    signal.throwIfAborted();
    // Candidate order does not order a batch DELETE/UPDATE's row locks. Commit
    // each chat independently so overlapping sweeps cannot hold one chat while
    // waiting for another. Recheck ownership and inactivity after selection.
    for (const candidate of candidates) {
      const inactive = and(
        scope,
        eq(windows.chatThreadId, candidate.id),
        isNull(windows.instanceId),
      );
      const removed = db.$with("deleted_orphaned_browser_chats").as(
        db.delete(windows).where(and(inactive, orphanedWindow())).returning({
          screenshotObjectKey: windows.screenshotObjectKey,
          chatThreadId: windows.chatThreadId,
          updatedAt: windows.updatedAt,
        }),
      );
      // The live-parent predicate is disjoint from deletion in this statement's
      // snapshot. Retained recovery still rotates through the bounded batch.
      const retained = db.$with("retained_browser_chats").as(
        db
          .update(windows)
          .set({ updatedAt: nowDate() })
          .where(and(inactive, not(orphanedWindow())))
          .returning({ id: windows.chatThreadId }),
      );
      // Keep the exact deleted preview and its durable cleanup handoff atomic.
      await db
        .with(removed, retained)
        .insert(browserSessionScreenshotDeletions)
        .select(
          new QueryBuilder()
            .select({
              objectKey: removed.screenshotObjectKey,
              chatThreadId: removed.chatThreadId,
              createdAt: removed.updatedAt,
            })
            .from(removed)
            .where(isNotNull(removed.screenshotObjectKey))
            .getSQL(),
        )
        .onConflictDoNothing();
      signal.throwIfAborted();
    }
  },
);

/** Independent creation recovery cannot hold up existing windows or their final stop. */
export const reconcileBrowsers$ = command(
  async ({ set }, owner: Owner | null, signal: AbortSignal) => {
    const [creation, windows] = await joinAll([
      set(recoverBrowserCreations$, owner, signal),
      set(reconcileBrowserWindows$, owner, signal),
    ]);
    signal.throwIfAborted();
    await set(deleteOrphanedBrowserChats$, owner, signal);
    return {
      checked: creation.checked + windows.checked,
      stopped: creation.stopped + windows.stopped,
      errors: creation.errors + windows.errors,
    };
  },
);
