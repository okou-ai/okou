import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import {
  NodeTunnelError,
  type NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { command, computed, state, type Computed, type State } from "ccstate";
import {
  array,
  boolean,
  enum as zEnum,
  number,
  object,
  string,
  type infer as Infer,
} from "zod";

import {
  acquireControl$,
  ControlRefused,
  postNodeLocalAgentJson,
} from "../node-tunnel-transport.ts";
import { remoteDeviceDirectory$ } from "../remote-device-directory.ts";
import { onDomEventFn, resetSignal, setLoop } from "../utils.ts";

export interface PanelTunnel {
  readonly session: NodeTunnelSession;
  readonly ensureFresh: () => Promise<void>;
}

const harnessSchema = zEnum(["claude", "codex", "antigravity"]);
export type Harness = Infer<typeof harnessSchema>;

const sessionStatusSchema = zEnum([
  "waiting_approval",
  "running",
  "done",
  "idle",
  "error",
]);
export type SessionStatus = Infer<typeof sessionStatusSchema>;

const hookInstallStatusSchema = zEnum([
  "ready",
  "missing",
  "outdated",
  "untrusted",
  "cli_not_found",
]);

const hooksHealthSchema = object({
  claude: hookInstallStatusSchema,
  codex: hookInstallStatusSchema,
  antigravity: hookInstallStatusSchema,
});
export type HooksHealth = Infer<typeof hooksHealthSchema>;

const pendingApprovalSchema = object({
  id: string(),
  harness: harnessSchema,
  sessionId: string(),
  toolName: string(),
  command: string(),
  createdAtMs: number(),
  expiresAtMs: number(),
});
export type PendingApproval = Infer<typeof pendingApprovalSchema>;

const subagentSchema = object({
  id: string(),
  name: string(),
  status: sessionStatusSchema,
  startedAtMs: number(),
});

const sessionSnapshotSchema = object({
  key: string(),
  harness: harnessSchema,
  sessionId: string(),
  cwd: string(),
  status: sessionStatusSchema,
  startedAtMs: number(),
  updatedAtMs: number(),
  activity: string(),
  canApprove: boolean(),
  subagents: array(subagentSchema),
});
export type LocalAgentSession = Infer<typeof sessionSnapshotSchema>;

const approvalResolutionSchema = object({
  approvalId: string(),
  harness: harnessSchema,
  outcome: zEnum(["allowed", "denied", "terminal", "timeout"]),
  atMs: number(),
});

const cwdSummarySchema = object({
  cwd: string(),
  waiting: number().int().nonnegative(),
  running: number().int().nonnegative(),
  total: number().int().nonnegative(),
});

const summarySnapshotSchema = object({
  revision: number().int().nonnegative(),
  hooks: hooksHealthSchema,
  byCwd: array(cwdSummarySchema),
});
type LocalAgentSummarySnapshot = Infer<typeof summarySnapshotSchema>;

const sessionsSnapshotSchema = object({
  revision: number().int().nonnegative(),
  path: string(),
  hooks: hooksHealthSchema,
  approvals: array(pendingApprovalSchema),
  sessions: array(sessionSnapshotSchema),
  lastResolution: approvalResolutionSchema.optional(),
});
type LocalAgentSessionsSnapshot = Infer<typeof sessionsSnapshotSchema>;

export type LocalAgentPanelState =
  | { readonly kind: "connecting" }
  | { readonly kind: "ready"; readonly snapshot: LocalAgentSessionsSnapshot }
  | { readonly kind: "unsupported" }
  | { readonly kind: "offline" };

export interface FolderAgentCounts {
  readonly waiting: number;
  readonly running: number;
  readonly total: number;
}

export interface DenyDraft {
  readonly approvalId: string;
  readonly open: boolean;
  readonly text: string;
}

function normalizeDir(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.length <= 1) {
    return trimmed;
  }
  return trimmed.replace(/\/+$/u, "");
}

function pathMatchesFolder(sessionCwd: string, folderPath: string): boolean {
  const cwd = normalizeDir(sessionCwd);
  const target = normalizeDir(folderPath);
  if (!cwd || !target) {
    return false;
  }
  if (cwd === target) {
    return true;
  }
  if (target === "/") {
    return cwd.startsWith("/");
  }
  return cwd.startsWith(target + "/");
}

export function matchFolderAgentSummary(
  summary: LocalAgentSummarySnapshot | undefined,
  folderPath: string | null | undefined,
): FolderAgentCounts | null {
  if (!summary || !folderPath) {
    return null;
  }
  let waiting = 0;
  let running = 0;
  let total = 0;
  for (const entry of summary.byCwd) {
    if (pathMatchesFolder(entry.cwd, folderPath)) {
      waiting += entry.waiting;
      running += entry.running;
      total += entry.total;
    }
  }
  return total > 0 ? { waiting, running, total } : null;
}

export function folderAgentBadgeKey(
  summaries: ReadonlyMap<string, LocalAgentSummarySnapshot>,
  connectionId: string | null | undefined,
  folderPath: string | null | undefined,
): string {
  if (!connectionId || !folderPath) {
    return "";
  }
  const counts = matchFolderAgentSummary(
    summaries.get(connectionId),
    folderPath,
  );
  if (!counts) {
    return "";
  }
  if (counts.waiting > 0) {
    return `w:${counts.waiting}`;
  }
  return counts.running > 0 ? `r:${counts.running}` : "";
}

export type LocalAgentHostKind = "desktop" | "standalone";

export const connectionHostKindById$ = computed(async (get) => {
  const devices = await get(remoteDeviceDirectory$);
  const kinds = new Map<string, LocalAgentHostKind>();
  for (const device of devices) {
    for (const connection of device.connections) {
      if (connection.kind === "desktop" || connection.kind === "standalone") {
        kinds.set(connection.id, connection.kind);
      }
    }
  }
  return kinds;
});

export type HooksSetupState =
  "ready" | "no_cli" | "outdated" | "untrusted" | "missing";

export function classifyHooksSetup(hooks: HooksHealth): HooksSetupState {
  const statuses = [hooks.claude, hooks.codex, hooks.antigravity];
  if (statuses.includes("ready")) {
    return "ready";
  }
  if (
    statuses.every((status) => {
      return status === "cli_not_found";
    })
  ) {
    return "no_cli";
  }
  if (statuses.includes("outdated")) {
    return "outdated";
  }
  if (statuses.includes("untrusted")) {
    return "untrusted";
  }
  return "missing";
}

function sameHooksHealth(a: HooksHealth, b: HooksHealth): boolean {
  return (
    a.claude === b.claude &&
    a.codex === b.codex &&
    a.antigravity === b.antigravity
  );
}

function sameSummaryContent(
  a: LocalAgentSummarySnapshot | undefined,
  b: LocalAgentSummarySnapshot,
): boolean {
  if (!a || !sameHooksHealth(a.hooks, b.hooks)) {
    return false;
  }
  if (a.byCwd.length !== b.byCwd.length) {
    return false;
  }
  return a.byCwd.every((entry, index) => {
    const next = b.byCwd[index];
    return (
      next !== undefined &&
      entry.cwd === next.cwd &&
      entry.waiting === next.waiting &&
      entry.running === next.running &&
      entry.total === next.total
    );
  });
}

function samePendingApproval(
  a: PendingApproval | null,
  b: PendingApproval | null,
): boolean {
  if (a === b) {
    return true;
  }
  if (!a || !b) {
    return false;
  }
  return (
    a.id === b.id &&
    a.harness === b.harness &&
    a.toolName === b.toolName &&
    a.command === b.command &&
    a.expiresAtMs === b.expiresAtMs
  );
}

const MAX_SSE_BUFFER_BYTES = 262_144;

async function* readSseFrames(
  body: ReadableStream<Uint8Array>,
): AsyncGenerator<unknown> {
  const decoder = new TextDecoder();
  let pending = "";
  for await (const chunk of body) {
    pending += decoder.decode(chunk, { stream: true });
    if (pending.length > MAX_SSE_BUFFER_BYTES) {
      throw new Error("Oversized local-agent event");
    }
    const events = pending.split("\n\n");
    pending = events.pop() ?? "";
    for (const event of events) {
      if (event.startsWith("data: ")) {
        yield JSON.parse(event.slice(6));
      }
    }
  }
}

export function isHostUnsupported(error: unknown): boolean {
  return (
    error instanceof ControlRefused &&
    error.response.status === 409 &&
    error.response.body.error.code === "HOST_UNSUPPORTED"
  );
}

// Rollout fallback (surface: new App -> older installed okou-node).
// Treats node-side refusal/404 for svc:local-agent as an explicit upgrade
// prompt instead of a retry loop until the node minimum version floor requires
// node.local-agent.v1. Follow-up: agency-deployment-compatibility-cleanup.
function isUnsupportedServiceError(error: unknown): boolean {
  if (isHostUnsupported(error)) {
    return true;
  }
  if (error instanceof NodeTunnelError) {
    return (
      error.code === "refused" ||
      error.code === "unauthorized" ||
      error.code === "unsupported"
    );
  }
  return false;
}

type SseOpenOutcome =
  | { readonly kind: "stream"; readonly body: ReadableStream<Uint8Array> }
  | { readonly kind: "unsupported" }
  | { readonly kind: "error" };

async function openLocalAgentSse(
  session: NodeTunnelSession,
  path: string,
  signal: AbortSignal,
): Promise<SseOpenOutcome> {
  signal.throwIfAborted();
  const [fetched] = await Promise.allSettled([
    nodeTunnelFetch(session, "svc:local-agent", {
      method: "GET",
      path,
      headers: { Accept: "text/event-stream" },
      signal,
    }),
  ]);
  signal.throwIfAborted();
  if (fetched.status === "rejected") {
    return {
      kind: isUnsupportedServiceError(fetched.reason) ? "unsupported" : "error",
    };
  }
  const response = fetched.value;
  if (response.status === 404 || response.status === 405) {
    return { kind: "unsupported" };
  }
  if (response.status !== 200) {
    return { kind: "error" };
  }
  return { kind: "stream", body: response.body };
}

// ---------------------------------------------------------------------------
// Sidebar summary SSE streams (one stream per unique visible connectionId,
// mirroring node-resources.ts: stops only on HOST_UNSUPPORTED / 404, pauses on hidden)
// ---------------------------------------------------------------------------

const summaryByConnection$ = state<
  ReadonlyMap<string, LocalAgentSummarySnapshot>
>(new Map());
const unsupportedSummaryConnections$ = state<ReadonlySet<string>>(new Set());
const summaryConnectionIds$ = state<readonly string[]>([]);
const activeSummaryKey$ = state("");
const resetSummaryStreams$ = resetSignal();

export const localAgentSummaries$ = computed((get) => {
  return get(summaryByConnection$);
});

const markSummaryUnsupported$ = command(
  ({ get, set }, connectionId: string) => {
    const next = new Set(get(unsupportedSummaryConnections$));
    next.add(connectionId);
    set(unsupportedSummaryConnections$, next);
  },
);

const applySummarySnapshot$ = command(
  ({ get, set }, connectionId: string, snapshot: LocalAgentSummarySnapshot) => {
    const current = get(summaryByConnection$);
    if (sameSummaryContent(current.get(connectionId), snapshot)) {
      return;
    }
    const next = new Map(current);
    next.set(connectionId, snapshot);
    set(summaryByConnection$, next);
  },
);

async function consumeSummaryFrames(
  body: ReadableStream<Uint8Array>,
  onSnapshot: (snapshot: LocalAgentSummarySnapshot) => void,
  signal: AbortSignal,
): Promise<"ended" | "error"> {
  const reader = readSseFrames(body)[Symbol.asyncIterator]();
  for (;;) {
    const [step] = await Promise.allSettled([reader.next()]);
    signal.throwIfAborted();
    if (step.status === "rejected") {
      return step.reason instanceof NodeTunnelError ? "error" : "ended";
    }
    if (step.value.done) {
      return "ended";
    }
    const snapshot = summarySnapshotSchema.parse(step.value.value);
    onSnapshot(snapshot);
  }
}

const readSummaryConnection$ = command(
  async (
    { set },
    connectionId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [acquired] = await Promise.allSettled([
      set(acquireControl$, connectionId, signal),
    ]);
    signal.throwIfAborted();
    if (acquired.status === "rejected") {
      if (isHostUnsupported(acquired.reason)) {
        set(markSummaryUnsupported$, connectionId);
        return true;
      }
      return false;
    }
    const { session, release } = acquired.value;
    const outcome = await (async (): Promise<
      "ended" | "unsupported" | "error"
    > => {
      const opened = await openLocalAgentSse(
        session,
        "/v1/local-agent/summary",
        signal,
      );
      if (opened.kind !== "stream") {
        return opened.kind;
      }
      return await consumeSummaryFrames(
        opened.body,
        (snapshot) => {
          set(applySummarySnapshot$, connectionId, snapshot);
        },
        signal,
      );
    })().finally(release);
    signal.throwIfAborted();
    if (outcome === "unsupported") {
      set(markSummaryUnsupported$, connectionId);
      return true;
    }
    return false;
  },
);

const syncSummaryLoops$ = command(({ get, set }, parent: AbortSignal) => {
  if (parent.aborted || document.hidden) {
    set(resetSummaryStreams$);
    set(activeSummaryKey$, "");
    return;
  }
  const unsupported = get(unsupportedSummaryConnections$);
  const ids = get(summaryConnectionIds$).filter((id) => {
    return !unsupported.has(id);
  });
  const key = JSON.stringify(ids);
  if (key === get(activeSummaryKey$)) {
    return;
  }
  set(activeSummaryKey$, key);
  const streamSignal = set(resetSummaryStreams$, parent);
  for (const connectionId of ids) {
    setLoop(
      async () => {
        return await set(readSummaryConnection$, connectionId, streamSignal);
      },
      5000,
      streamSignal,
    );
  }
});

export const bindLocalAgentWorkspace$ = command(
  ({ set }, signal: AbortSignal) => {
    set(summaryByConnection$, new Map());
    set(unsupportedSummaryConnections$, new Set());
    set(summaryConnectionIds$, []);
    set(activeSummaryKey$, "");
    document.addEventListener(
      "visibilitychange",
      onDomEventFn(() => {
        set(syncSummaryLoops$, signal);
      }),
      { signal },
    );
    signal.addEventListener(
      "abort",
      () => {
        set(summaryConnectionIds$, []);
        set(activeSummaryKey$, "");
        set(summaryByConnection$, new Map());
        set(unsupportedSummaryConnections$, new Set());
      },
      { once: true },
    );
  },
);

export const syncLocalAgentSummaryConnections$ = command(
  ({ set }, connectionIds: readonly string[], signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    set(summaryConnectionIds$, [...new Set(connectionIds)].sort());
    set(syncSummaryLoops$, signal);
  },
);

// ---------------------------------------------------------------------------
// Panel-scoped /v1/local-agent/sessions SSE stream & approval actions
// (constructed inside createLocalPanelSignals via computed, sharing the panel's
// single dedicated Control lease)
// ---------------------------------------------------------------------------

async function consumePanelFrames(
  body: ReadableStream<Uint8Array>,
  onSnapshot: (snapshot: LocalAgentSessionsSnapshot) => void,
  signal: AbortSignal,
): Promise<"ended" | "error"> {
  const reader = readSseFrames(body)[Symbol.asyncIterator]();
  for (;;) {
    const [step] = await Promise.allSettled([reader.next()]);
    signal.throwIfAborted();
    if (step.status === "rejected") {
      return step.reason instanceof NodeTunnelError ? "error" : "ended";
    }
    if (step.value.done) {
      return "ended";
    }
    const snapshot = sessionsSnapshotSchema.parse(step.value.value);
    onSnapshot(snapshot);
  }
}

function createApprovalCommands(
  tunnel$: Computed<PanelTunnel | null>,
  expandedApprovalIdState$: State<string | null>,
  denyDraftState$: State<DenyDraft | null>,
) {
  const submitDecision$ = command(
    async (
      { get, set },
      approvalId: string,
      body: { readonly decision: "allow" | "deny"; readonly message?: string },
      signal: AbortSignal,
    ) => {
      const tunnel = get(tunnel$);
      if (!tunnel) {
        throw new Error("Local computer is offline");
      }
      await tunnel.ensureFresh();
      signal.throwIfAborted();
      const response = await postNodeLocalAgentJson(
        tunnel.session,
        `/v1/local-agent/approvals/${encodeURIComponent(approvalId)}`,
        body,
        signal,
      );
      signal.throwIfAborted();
      if (response.status === 200 || response.status === 409) {
        set(expandedApprovalIdState$, null);
        set(denyDraftState$, null);
        return;
      }
      throw new Error(`Approval request failed (${response.status})`);
    },
  );

  const allowApproval$ = command(
    async ({ set }, approvalId: string, signal: AbortSignal) => {
      await set(submitDecision$, approvalId, { decision: "allow" }, signal);
    },
  );

  const denyApproval$ = command(
    async (
      { set },
      approvalId: string,
      reason: string | undefined,
      signal: AbortSignal,
    ) => {
      const trimmed = reason?.trim();
      await set(
        submitDecision$,
        approvalId,
        trimmed ? { decision: "deny", message: trimmed } : { decision: "deny" },
        signal,
      );
    },
  );

  const toggleApprovalExpanded$ = command(
    ({ get, set }, approvalId: string) => {
      set(
        expandedApprovalIdState$,
        get(expandedApprovalIdState$) === approvalId ? null : approvalId,
      );
    },
  );

  const toggleDenyReason$ = command(({ get, set }, approvalId: string) => {
    const current = get(denyDraftState$);
    if (current?.approvalId === approvalId && current.open) {
      set(denyDraftState$, null);
    } else {
      set(denyDraftState$, { approvalId, open: true, text: "" });
    }
  });

  const setDenyReasonText$ = command(
    ({ set }, approvalId: string, text: string) => {
      set(denyDraftState$, { approvalId, open: true, text });
    },
  );

  return {
    allowApproval$,
    denyApproval$,
    toggleApprovalExpanded$,
    toggleDenyReason$,
    setDenyReasonText$,
  };
}

function createPanelReads(
  panelState$: State<LocalAgentPanelState>,
  headApprovalState$: State<PendingApproval | null>,
  firstAgentHasSessionsState$: State<boolean | null>,
  expandedApprovalIdState$: State<string | null>,
  denyDraftState$: State<DenyDraft | null>,
) {
  return {
    kind$: computed((get) => {
      return get(panelState$).kind;
    }),
    sessions$: computed((get): readonly LocalAgentSession[] => {
      const current = get(panelState$);
      return current.kind === "ready" ? current.snapshot.sessions : [];
    }),
    sessionCount$: computed((get) => {
      const current = get(panelState$);
      return current.kind === "ready" ? current.snapshot.sessions.length : 0;
    }),
    hooks$: computed((get): HooksHealth | null => {
      const current = get(panelState$);
      return current.kind === "ready" ? current.snapshot.hooks : null;
    }),
    headApproval$: computed((get) => {
      return get(headApprovalState$);
    }),
    extraApprovalCount$: computed((get) => {
      const current = get(panelState$);
      return current.kind === "ready"
        ? Math.max(0, current.snapshot.approvals.length - 1)
        : 0;
    }),
    firstAgentHasSessions$: computed((get) => {
      return get(firstAgentHasSessionsState$);
    }),
    expandedApprovalId$: computed((get) => {
      return get(expandedApprovalIdState$);
    }),
    denyDraft$: computed((get) => {
      return get(denyDraftState$);
    }),
  };
}

export function createLocalAgentPanel(
  path: string,
  tunnel$: Computed<PanelTunnel | null>,
) {
  const panelState$ = state<LocalAgentPanelState>({ kind: "connecting" });
  const headApprovalState$ = state<PendingApproval | null>(null);
  const firstAgentHasSessionsState$ = state<boolean | null>(null);
  const expandedApprovalIdState$ = state<string | null>(null);
  const denyDraftState$ = state<DenyDraft | null>(null);

  const recordFirstAgent$ = command(({ get, set }, hasSessions: boolean) => {
    if (get(firstAgentHasSessionsState$) === null) {
      set(firstAgentHasSessionsState$, hasSessions);
    }
  });

  const applySnapshot$ = command(
    ({ get, set }, snapshot: LocalAgentSessionsSnapshot) => {
      set(panelState$, { kind: "ready", snapshot });
      const nextHead = snapshot.approvals[0] ?? null;
      if (!samePendingApproval(get(headApprovalState$), nextHead)) {
        set(headApprovalState$, nextHead);
      }
      set(recordFirstAgent$, snapshot.sessions.length > 0);
    },
  );

  const setUnavailable$ = command(
    ({ set }, kind: "offline" | "unsupported") => {
      set(panelState$, { kind });
      set(headApprovalState$, null);
      set(recordFirstAgent$, false);
    },
  );

  const readOnTunnelOnce$ = command(
    async (
      { set },
      tunnel: PanelTunnel,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const [fresh] = await Promise.allSettled([tunnel.ensureFresh()]);
      signal.throwIfAborted();
      if (fresh.status === "rejected") {
        set(setUnavailable$, "offline");
        return false;
      }
      const query = new URLSearchParams({ path });
      const opened = await openLocalAgentSse(
        tunnel.session,
        `/v1/local-agent/sessions?${query.toString()}`,
        signal,
      );
      signal.throwIfAborted();
      if (opened.kind === "unsupported") {
        set(setUnavailable$, "unsupported");
        return true;
      }
      if (opened.kind === "error") {
        set(setUnavailable$, "offline");
        return false;
      }
      const outcome = await consumePanelFrames(
        opened.body,
        (snapshot) => {
          set(applySnapshot$, snapshot);
        },
        signal,
      );
      signal.throwIfAborted();
      if (outcome === "error") {
        set(setUnavailable$, "offline");
      }
      return false;
    },
  );

  const streamOnTunnel$ = command(
    ({ set }, tunnel: PanelTunnel, signal: AbortSignal) => {
      setLoop(
        async () => {
          return await set(readOnTunnelOnce$, tunnel, signal);
        },
        5000,
        signal,
      );
    },
  );

  const markOffline$ = command(({ set }) => {
    set(setUnavailable$, "offline");
  });

  const markUnsupported$ = command(({ set }) => {
    set(setUnavailable$, "unsupported");
  });

  return {
    ...createPanelReads(
      panelState$,
      headApprovalState$,
      firstAgentHasSessionsState$,
      expandedApprovalIdState$,
      denyDraftState$,
    ),
    streamOnTunnel$,
    markOffline$,
    markUnsupported$,
    ...createApprovalCommands(
      tunnel$,
      expandedApprovalIdState$,
      denyDraftState$,
    ),
  };
}

export type LocalAgentPanel = ReturnType<typeof createLocalAgentPanel>;
