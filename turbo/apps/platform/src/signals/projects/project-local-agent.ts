import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import {
  NodeTunnelError,
  type NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { command, computed, state } from "ccstate";
import {
  array,
  boolean,
  enum as zEnum,
  number,
  object,
  string,
  type infer as Infer,
} from "zod";

import { now } from "../../lib/time.ts";
import {
  acquireControl$,
  ControlRefused,
  postNodeLocalAgentJson,
} from "../node-tunnel-transport.ts";
import { onDomEventFn, resetSignal, setLoop } from "../utils.ts";

export const harnessSchema = zEnum(["claude", "codex", "antigravity"]);
export type Harness = Infer<typeof harnessSchema>;

export const sessionStatusSchema = zEnum([
  "waiting_approval",
  "running",
  "done",
  "idle",
  "error",
]);
export type SessionStatus = Infer<typeof sessionStatusSchema>;

export const hookInstallStatusSchema = zEnum([
  "ready",
  "missing",
  "outdated",
  "untrusted",
  "cli_not_found",
]);
export type HookInstallStatus = Infer<typeof hookInstallStatusSchema>;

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
export type SubagentInfo = Infer<typeof subagentSchema>;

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
export type ApprovalResolution = Infer<typeof approvalResolutionSchema>;

const cwdSummarySchema = object({
  cwd: string(),
  waiting: number().int().nonnegative(),
  running: number().int().nonnegative(),
  total: number().int().nonnegative(),
});
export type CwdAgentSummary = Infer<typeof cwdSummarySchema>;

const summarySnapshotSchema = object({
  revision: number().int().nonnegative(),
  hooks: hooksHealthSchema,
  byCwd: array(cwdSummarySchema),
});
export type LocalAgentSummarySnapshot = Infer<typeof summarySnapshotSchema>;

const sessionsSnapshotSchema = object({
  revision: number().int().nonnegative(),
  path: string(),
  hooks: hooksHealthSchema,
  approvals: array(pendingApprovalSchema),
  sessions: array(sessionSnapshotSchema),
  lastResolution: approvalResolutionSchema.optional(),
});
export type LocalAgentSessionsSnapshot = Infer<typeof sessionsSnapshotSchema>;

export type LocalAgentPanelState =
  | { readonly kind: "connecting" }
  | { readonly kind: "ready"; readonly snapshot: LocalAgentSessionsSnapshot }
  | { readonly kind: "unsupported" }
  | { readonly kind: "offline" };

export type ApprovalActionOutcome =
  | { readonly kind: "resolved" }
  | { readonly kind: "already_resolved" }
  | { readonly kind: "not_found" }
  | { readonly kind: "offline" };

export interface FolderAgentCounts {
  readonly waiting: number;
  readonly running: number;
  readonly total: number;
}

function normalizeDir(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.length <= 1) {
    return trimmed;
  }
  return trimmed.replace(/\/+$/u, "");
}

export function pathMatchesFolder(
  sessionCwd: string,
  folderPath: string,
): boolean {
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

export function hasAnyReadyHook(hooks: HooksHealth): boolean {
  return (
    hooks.claude === "ready" ||
    hooks.codex === "ready" ||
    hooks.antigravity === "ready"
  );
}

const MAX_SSE_BUFFER_BYTES = 262_144;

async function* parseSseEvents<T>(
  body: ReadableStream<Uint8Array>,
  parse: (value: unknown) => T,
): AsyncGenerator<T> {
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
        yield parse(JSON.parse(event.slice(6)));
      }
    }
  }
}

// Rollout fallback (surface: new App -> older installed okou-node).
// Treats node-side refusal/404 for svc:local-agent as an explicit upgrade
// prompt instead of a retry loop until the node minimum version floor requires
// node.local-agent.v1. Follow-up: agency-deployment-compatibility-cleanup.
function isUnsupportedServiceError(error: unknown): boolean {
  if (error instanceof ControlRefused) {
    return error.response.status === 409;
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

async function consumeLocalAgentSse<T>(
  session: NodeTunnelSession,
  path: string,
  parse: (value: unknown) => T,
  onSnapshot: (snapshot: T) => void,
  signal: AbortSignal,
): Promise<"ended" | "unsupported" | "error"> {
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
    return isUnsupportedServiceError(fetched.reason) ? "unsupported" : "error";
  }
  const response = fetched.value;
  if (response.status === 404 || response.status === 405) {
    return "unsupported";
  }
  if (response.status !== 200) {
    return "error";
  }
  for await (const snapshot of parseSseEvents(response.body, parse)) {
    signal.throwIfAborted();
    onSnapshot(snapshot);
  }
  return "ended";
}

// ---------------------------------------------------------------------------
// Sidebar summary SSE streams (one stream per unique visible connectionId)
// ---------------------------------------------------------------------------

const summaryByConnection$ = state<
  ReadonlyMap<string, LocalAgentSummarySnapshot>
>(new Map());
const unsupportedSummaryConnections$ = state<ReadonlySet<string>>(new Set());
const activeSummaryKey$ = state("");
const summaryWorkspace$ = state<{
  readonly connectionIds: readonly string[];
  readonly signal: AbortSignal;
} | null>(null);
const resetSummaryStreams$ = resetSignal();

export const localAgentSummaries$ = computed((get) => {
  return get(summaryByConnection$);
});

const readSummaryConnection$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [acquired] = await Promise.allSettled([
      set(acquireControl$, connectionId, signal),
    ]);
    signal.throwIfAborted();
    if (acquired.status === "rejected") {
      if (acquired.reason instanceof ControlRefused) {
        if (acquired.reason.response.status === 409) {
          const next = new Set(get(unsupportedSummaryConnections$));
          next.add(connectionId);
          set(unsupportedSummaryConnections$, next);
        }
        return true;
      }
      return false;
    }
    const { session, release } = acquired.value;
    const [consumed] = await Promise.allSettled([
      consumeLocalAgentSse(
        session,
        "/v1/local-agent/summary",
        (value) => {
          return summarySnapshotSchema.parse(value);
        },
        (snapshot) => {
          const next = new Map(get(summaryByConnection$));
          next.set(connectionId, snapshot);
          set(summaryByConnection$, next);
        },
        signal,
      ),
    ]).finally(release);
    signal.throwIfAborted();
    if (consumed.status === "fulfilled" && consumed.value === "unsupported") {
      const next = new Set(get(unsupportedSummaryConnections$));
      next.add(connectionId);
      set(unsupportedSummaryConnections$, next);
      return true;
    }
    return false;
  },
);

const restartSummaryStreams$ = command(({ get, set }) => {
  const workspace = get(summaryWorkspace$);
  if (!workspace || workspace.signal.aborted) {
    set(resetSummaryStreams$);
    set(activeSummaryKey$, "");
    return;
  }
  if (document.hidden) {
    set(resetSummaryStreams$);
    set(activeSummaryKey$, "");
    return;
  }
  const unsupported = get(unsupportedSummaryConnections$);
  const ids = workspace.connectionIds.filter((id) => {
    return !unsupported.has(id);
  });
  const key = JSON.stringify(ids);
  if (key === get(activeSummaryKey$)) {
    return;
  }
  set(activeSummaryKey$, key);
  const streamSignal = set(resetSummaryStreams$, workspace.signal);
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
  ({ get, set }, signal: AbortSignal) => {
    set(summaryByConnection$, new Map());
    set(unsupportedSummaryConnections$, new Set());
    set(activeSummaryKey$, "");
    set(summaryWorkspace$, { connectionIds: [], signal });
    document.addEventListener(
      "visibilitychange",
      onDomEventFn(() => {
        set(restartSummaryStreams$);
      }),
      { signal },
    );
    signal.addEventListener(
      "abort",
      () => {
        if (get(summaryWorkspace$)?.signal !== signal) {
          return;
        }
        set(summaryWorkspace$, null);
        set(summaryByConnection$, new Map());
        set(unsupportedSummaryConnections$, new Set());
        set(activeSummaryKey$, "");
      },
      { once: true },
    );
  },
);

export const syncLocalAgentSummaryConnections$ = command(
  ({ get, set }, connectionIds: readonly string[]) => {
    const workspace = get(summaryWorkspace$);
    if (!workspace || workspace.signal.aborted) {
      return;
    }
    const sorted = [...new Set(connectionIds)].sort();
    set(summaryWorkspace$, { connectionIds: sorted, signal: workspace.signal });
    set(restartSummaryStreams$);
  },
);

// ---------------------------------------------------------------------------
// Panel-scoped /v1/local-agent/sessions SSE stream & approval action
// ---------------------------------------------------------------------------

export interface PanelSessionProvider {
  readonly path: string;
  readonly getSession: (
    owner: AbortSignal,
  ) => Promise<NodeTunnelSession | null>;
}

const panelAgentState$ = state<LocalAgentPanelState>({ kind: "connecting" });
const panelProvider$ = state<PanelSessionProvider | null>(null);
const localResolutionNotice$ = state<ApprovalResolution | null>(null);
const expandedApprovalId$ = state<string | null>(null);
const denyDraft$ = state<{
  readonly approvalId: string;
  readonly open: boolean;
  readonly text: string;
} | null>(null);
const countdownNow$ = state(now());
const countdownActive$ = state(false);
const resetCountdown$ = resetSignal();

export const localAgentPanelState$ = computed((get) => {
  return get(panelAgentState$);
});

export const localAgentCountdownNow$ = computed((get) => {
  return get(countdownNow$);
});

export const localApprovalExpandedId$ = computed((get) => {
  return get(expandedApprovalId$);
});

export const localApprovalDenyDraft$ = computed((get) => {
  return get(denyDraft$);
});

export const toggleApprovalExpanded$ = command(
  ({ get, set }, approvalId: string) => {
    set(
      expandedApprovalId$,
      get(expandedApprovalId$) === approvalId ? null : approvalId,
    );
  },
);

export const toggleDenyReason$ = command(({ get, set }, approvalId: string) => {
  const current = get(denyDraft$);
  if (current?.approvalId === approvalId && current.open) {
    set(denyDraft$, null);
  } else {
    set(denyDraft$, { approvalId, open: true, text: "" });
  }
});

export const setDenyReasonText$ = command(
  ({ set }, approvalId: string, text: string) => {
    set(denyDraft$, { approvalId, open: true, text });
  },
);

const syncApprovalCountdown$ = command(
  ({ get, set }, hasApprovals: boolean, parent: AbortSignal) => {
    if (!hasApprovals) {
      if (get(countdownActive$)) {
        set(countdownActive$, false);
        set(resetCountdown$);
      }
      return;
    }
    set(countdownNow$, now());
    if (get(countdownActive$)) {
      return;
    }
    set(countdownActive$, true);
    const loopSignal = set(resetCountdown$, parent);
    loopSignal.addEventListener(
      "abort",
      () => {
        set(countdownActive$, false);
      },
      { once: true },
    );
    setLoop(
      () => {
        set(countdownNow$, now());
        return false;
      },
      1000,
      loopSignal,
    );
  },
);

export const localAgentResolutionNotice$ = computed((get) => {
  const panel = get(panelAgentState$);
  const serverNotice =
    panel.kind === "ready" ? (panel.snapshot.lastResolution ?? null) : null;
  const localNotice = get(localResolutionNotice$);
  if (serverNotice && localNotice) {
    return serverNotice.atMs >= localNotice.atMs ? serverNotice : localNotice;
  }
  return serverNotice ?? localNotice;
});

const readPanelLocalAgent$ = command(
  async (
    { set },
    provider: PanelSessionProvider,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const session = await provider.getSession(signal);
    signal.throwIfAborted();
    if (!session) {
      set(panelAgentState$, { kind: "offline" });
      return true;
    }
    const query = new URLSearchParams({ path: provider.path });
    const [consumed] = await Promise.allSettled([
      consumeLocalAgentSse(
        session,
        `/v1/local-agent/sessions?${query.toString()}`,
        (value) => {
          return sessionsSnapshotSchema.parse(value);
        },
        (snapshot) => {
          set(panelAgentState$, { kind: "ready", snapshot });
          set(syncApprovalCountdown$, snapshot.approvals.length > 0, signal);
        },
        signal,
      ),
    ]);
    signal.throwIfAborted();
    if (consumed.status === "fulfilled" && consumed.value === "unsupported") {
      set(panelAgentState$, { kind: "unsupported" });
      return true;
    }
    if (consumed.status === "rejected" || consumed.value === "error") {
      set(panelAgentState$, { kind: "offline" });
    }
    return false;
  },
);

export const setupLocalAgentPanel$ = command(
  ({ get, set }, provider: PanelSessionProvider, signal: AbortSignal) => {
    set(panelProvider$, provider);
    set(panelAgentState$, { kind: "connecting" });
    set(localResolutionNotice$, null);
    set(expandedApprovalId$, null);
    set(denyDraft$, null);
    setLoop(
      async () => {
        return await set(readPanelLocalAgent$, provider, signal);
      },
      5000,
      signal,
    );
    signal.addEventListener(
      "abort",
      () => {
        if (get(panelProvider$) === provider) {
          set(panelProvider$, null);
          set(panelAgentState$, { kind: "connecting" });
          set(localResolutionNotice$, null);
          set(expandedApprovalId$, null);
          set(denyDraft$, null);
          set(syncApprovalCountdown$, false, signal);
        }
      },
      { once: true },
    );
  },
);

export const resolveLocalApproval$ = command(
  async (
    { get, set },
    params: {
      readonly approvalId: string;
      readonly harness: Harness;
      readonly decision: "allow" | "deny";
      readonly reason?: string;
    },
    signal: AbortSignal,
  ): Promise<ApprovalActionOutcome> => {
    const provider = get(panelProvider$);
    if (!provider) {
      return { kind: "offline" };
    }
    const session = await provider.getSession(signal);
    signal.throwIfAborted();
    if (!session) {
      return { kind: "offline" };
    }
    const body =
      params.decision === "deny" && params.reason?.trim()
        ? { decision: "deny", message: params.reason.trim() }
        : { decision: params.decision };
    const [posted] = await Promise.allSettled([
      postNodeLocalAgentJson(
        session,
        `/v1/local-agent/approvals/${encodeURIComponent(params.approvalId)}`,
        body,
        signal,
      ),
    ]);
    signal.throwIfAborted();
    if (posted.status === "rejected") {
      return { kind: "offline" };
    }
    const { status } = posted.value;
    if (status === 200) {
      set(expandedApprovalId$, null);
      set(denyDraft$, null);
      set(localResolutionNotice$, {
        approvalId: params.approvalId,
        harness: params.harness,
        outcome: params.decision === "allow" ? "allowed" : "denied",
        atMs: now(),
      });
      return { kind: "resolved" };
    }
    if (status === 409) {
      set(expandedApprovalId$, null);
      set(denyDraft$, null);
      set(localResolutionNotice$, {
        approvalId: params.approvalId,
        harness: params.harness,
        outcome: "terminal",
        atMs: now(),
      });
      return { kind: "already_resolved" };
    }
    return status === 404 ? { kind: "not_found" } : { kind: "offline" };
  },
);
