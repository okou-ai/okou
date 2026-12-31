import { panelSearchParams$, syncRoutePanel$ } from "../route.ts";
import { command, computed, state, type Computed } from "ccstate";
import pLimit from "p-limit";
import { animationFrame } from "signal-timers";
import { array, number, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { LocalBridgeResponseError } from "@okouai/core/node-tunnel/v3/loopback";
import { captureSentryLogError } from "../../lib/sentry.ts";
import {
  ControlRefused,
  requestNodeFs$,
  tryAcquireDedicatedControl$,
  fetchNodeJson,
  type NodeFsTunnel,
  type NodeTunnelOutcome,
} from "../node-tunnel-transport.ts";
import { onDomEventFn, resetSignal } from "../utils.ts";
import { setAblyLoop$ } from "../realtime.ts";

import {
  gitSelection$,
  hasChange,
  loadGitDetail,
} from "./project-git-review.ts";

function isHostUnsupported(error: unknown): boolean {
  return (
    error instanceof ControlRefused &&
    error.response.status === 409 &&
    error.response.body.error.code === "HOST_UNSUPPORTED"
  );
}

const headSchema = object({
  branch: string().nullable(),
  oid: string().nullable(),
});
const summarySchema = headSchema.extend({
  count: number().int().nonnegative(),
  lines: object({
    additions: number().int().nonnegative(),
    deletions: number().int().nonnegative(),
  }).optional(),
});
export type GitSummary = Infer<typeof summarySchema>;
const statusSchema = headSchema
  .extend({
    files: array(object({ path: string(), xy: string().length(2) })).max(1000),
  })
  .transform(({ branch, oid, files }) => {
    const staged: typeof files = [];
    const unstaged: typeof files = [];
    const untracked: typeof files = [];
    for (const file of files) {
      if (file.xy === "??") {
        untracked.push(file);
        continue;
      }
      if (file.xy[0] !== ".") {
        staged.push(file);
      }
      if (file.xy[1] !== ".") {
        unstaged.push(file);
      }
    }
    return { branch, oid, count: files.length, staged, unstaged, untracked };
  });
export type GitStatus = Infer<typeof statusSchema>;
export type GitStatusError =
  "offline" | "failed" | "unsupported" | "notRepository" | "tooLarge";
export interface Folder {
  readonly connectionId: string;
  readonly path: string;
}

export function folderKey(project: Pick<Project, "connectionId" | "path">) {
  return JSON.stringify([project.connectionId, project.path]);
}

function parseGitStatus(
  response: NodeTunnelOutcome<unknown>,
): GitStatus | GitStatusError {
  if (response.kind === "ok") {
    const status = statusSchema.safeParse(response.value);
    return status.success ? status.data : "failed";
  }
  if (response.kind === "transport-error") {
    return "offline";
  }
  if (response.status === 404 || response.status === 405) {
    return "unsupported";
  }
  switch (response.code) {
    case "not_repository": {
      return "notRepository";
    }
    case "too_large": {
      return "tooLarge";
    }
    default: {
      return "failed";
    }
  }
}

function createLocalPanelSignals(folder: Folder) {
  const connection$ = state<
    NodeFsTunnel | "offline" | "unsupported" | "failed" | null
  >(null);
  const bridgeFailureReported$ = state(false);
  const reload$ = state(0);
  const status$ = computed(async (get) => {
    get(reload$);
    const tunnel = get(connection$);
    if (!tunnel || typeof tunnel === "string") {
      return tunnel;
    }
    const query = new URLSearchParams({ path: folder.path });
    return parseGitStatus(
      await fetchNodeJson(tunnel, "/v1/fs/git/status?" + query.toString()),
    );
  });
  const detail$ = computed(async (get) => {
    const tunnel = get(connection$);
    const choice = get(gitSelection$);
    if (!choice || !tunnel || typeof tunnel === "string") {
      return null;
    }
    const status = await get(status$);
    if (!status || typeof status === "string" || !hasChange(status, choice)) {
      return null;
    }
    return await loadGitDetail(tunnel, folder.path, choice);
  });

  // Only the connection belongs to the panel. A new lease invalidates both reads.
  const acquire$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const current = get(connection$);
    if (current && typeof current !== "string") {
      return;
    }
    const acquired = await set(
      tryAcquireDedicatedControl$,
      folder.connectionId,
      signal,
    );
    signal.throwIfAborted();
    if (acquired.kind === "error") {
      if (
        acquired.error instanceof LocalBridgeResponseError &&
        !get(bridgeFailureReported$)
      ) {
        captureSentryLogError("ProjectGit", [acquired.error]);
        set(bridgeFailureReported$, true);
      }
      set(
        connection$,
        isHostUnsupported(acquired.error) ? "unsupported" : "offline",
      );
      return;
    }
    const { lease } = acquired;
    const disconnected = () => {
      lease.release();
      set(connection$, "offline");
    };
    if (lease.signal.aborted) {
      disconnected();
      return;
    }
    lease.signal.addEventListener("abort", disconnected, {
      once: true,
      signal,
    });
    set(bridgeFailureReported$, false);
    set(connection$, {
      session: lease.session,
      ensureFresh: lease.ensureFresh,
    });
  });
  // Setup, Retry and a host notification can overlap. Recheck the lease
  // after each attempt so a successful one is shared by the whole panel.
  const attempts = pLimit(1);
  const connect$ = command(async ({ get, set }, signal: AbortSignal) => {
    await attempts(() => {
      return set(acquire$, signal);
    }).finally(() => {
      // A rejected ticket request has no tunnel outcome. End initial loading
      // without swallowing the error or writing after the panel closes.
      if (!signal.aborted && get(connection$) === null) {
        set(connection$, "failed");
      }
    });
    signal.throwIfAborted();
    return false;
  });
  const refresh$ = command(({ set }) => {
    set(reload$, (version) => {
      return version + 1;
    });
  });
  return { folder, status$, detail$, refresh$, connect$ };
}

interface GitWorkspace {
  readonly projectsById$: Computed<Map<string, Project>>;
  readonly hasLocalProjects$: Computed<boolean>;
  readonly visibleGitFolders$: Computed<Promise<Map<string, Folder>>>;
  readonly threadProjects$: Computed<Map<string, Project>>;
}
interface BoundGitWorkspace {
  readonly workspace: GitWorkspace;
  readonly signal: AbortSignal;
}
const boundWorkspace$ = state<BoundGitWorkspace | null>(null);
const resetWorkspace$ = resetSignal();
// The sidebar retains plain snapshots only. Each FS request releases its
// lease as soon as the summary arrives, even if the row stays visible.
interface SummaryRow {
  folder: Folder;
  summary?: GitSummary;
  stale?: boolean;
}
const summaries$ = state<ReadonlyMap<string, SummaryRow>>(new Map());
export const gitSummaries$ = computed((get) => {
  return get(summaries$);
});
const scheduled$ = state(false);
const panelSignals$ = state<ReturnType<typeof createLocalPanelSignals> | null>(
  null,
);
export const retryGitPanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const panel = get(panelSignals$);
    if (panel) {
      // Refresh a failed status read on a live lease. If the lease is gone,
      // acquiring its replacement will trigger the read instead.
      set(panel.refresh$);
      await set(panel.connect$, signal);
      signal.throwIfAborted();
      await get(panel.status$);
    }
  },
);
export const gitPanelStatus$ = computed((get) => {
  const panel = get(panelSignals$);
  return panel ? get(panel.status$) : null;
});
export const gitDetail$ = computed((get) => {
  const panel = get(panelSignals$);
  return panel ? get(panel.detail$) : undefined;
});
const hasGitConsumers$ = computed((get) => {
  return get(summaries$).size > 0 || !!get(panelSignals$);
});

export const gitProjectId$ = computed((get) => {
  const params = get(panelSearchParams$);
  if (
    params.get("pnl_type") !== "node" ||
    params.get("pnl_tool") !== "project"
  ) {
    return null;
  }
  return params.get("pnl_projectId");
});

const readSummary$ = command(
  async ({ get, set }, key: string, row: SummaryRow, signal: AbortSignal) => {
    const query = new URLSearchParams({ path: row.folder.path });
    const result = await set(
      requestNodeFs$,
      row.folder.connectionId,
      "/v1/fs/git/summary?" + query.toString(),
      signal,
    );
    signal.throwIfAborted();
    const current = get(summaries$);
    if (current.get(key) !== row) {
      return;
    }
    const summary =
      result.kind === "ok" ? summarySchema.parse(result.value) : undefined;
    set(summaries$, new Map(current).set(key, { folder: row.folder, summary }));
  },
);

export const bindGitWorkspace$ = command(
  ({ get, set }, workspace: GitWorkspace, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    const bindingSignal = set(resetWorkspace$, signal);
    const binding: BoundGitWorkspace = { workspace, signal: bindingSignal };
    set(summaries$, new Map());
    set(scheduled$, false);
    set(boundWorkspace$, binding);
    bindingSignal.addEventListener(
      "abort",
      () => {
        if (get(boundWorkspace$) !== binding) {
          return;
        }
        set(boundWorkspace$, null);
        set(summaries$, new Map());
        set(scheduled$, false);
      },
      { once: true },
    );
    set(syncVisibleGitFolders$);
  },
);

export const syncVisibleGitFolders$ = command(({ get, set }) => {
  const binding = get(boundWorkspace$);
  const projectId = get(gitProjectId$);
  if (binding && projectId) {
    const project = get(binding.workspace.projectsById$).get(projectId);
    const reader = get(panelSignals$);
    const key =
      project?.connectionId &&
      project.path &&
      project.connectionId === get(panelSearchParams$).get("pnl_connectionId")
        ? folderKey(project)
        : null;
    if (key !== (reader ? folderKey(reader.folder) : null)) {
      set(syncRoutePanel$);
    }
  }
  if (
    !binding ||
    binding.signal.aborted ||
    get(scheduled$) ||
    (!get(binding.workspace.hasLocalProjects$) && !get(summaries$).size)
  ) {
    return;
  }
  const { workspace, signal } = binding;
  set(scheduled$, true);
  animationFrame(
    onDomEventFn(async () => {
      if (signal.aborted || get(boundWorkspace$) !== binding) {
        return;
      }
      set(scheduled$, false);
      const visible = get(workspace.visibleGitFolders$);
      const wanted = await visible;
      signal.throwIfAborted();
      if (
        binding !== get(boundWorkspace$) ||
        visible !== get(workspace.visibleGitFolders$)
      ) {
        return;
      }
      const previous = get(summaries$);
      const next = new Map<string, SummaryRow>();
      const reads: Promise<void>[] = [];
      for (const [key, folder] of wanted) {
        const current = previous.get(key);
        const row =
          !current || current.stale
            ? { folder, summary: current?.summary }
            : current;
        next.set(key, row);
        if (row !== current) {
          reads.push(set(readSummary$, key, row, signal));
        }
      }
      if (reads.length || next.size !== previous.size) {
        set(summaries$, next);
      }
      await Promise.all(reads);
    }),
    { signal },
  );
});

// A folder owns its FS lease independently of the device's running sessions.
const resetGit$ = resetSignal();
export const syncGitPanel$ = command(
  async ({ get, set }, folder: Folder | null, parent: AbortSignal) => {
    parent.throwIfAborted();
    const current = get(panelSignals$);
    if (!folder) {
      if (current) {
        set(resetGit$);
      }
      return;
    }
    if (current && folderKey(current.folder) === folderKey(folder)) {
      return;
    }
    const signal = set(resetGit$, parent);
    const panel = createLocalPanelSignals(folder);
    set(panelSignals$, panel);
    signal.addEventListener(
      "abort",
      () => {
        if (get(panelSignals$) === panel) {
          set(panelSignals$, null);
        }
      },
      { once: true },
    );
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "computerUseHostsChanged",
        loopCommand$: panel.connect$,
      },
      signal,
    );
    await set(panel.connect$, signal);
  },
);

export const reloadThreadGit$ = command(({ get, set }, threadId: string) => {
  const binding = get(boundWorkspace$);
  if (!binding || binding.signal.aborted || !get(hasGitConsumers$)) {
    return;
  }
  const project = get(binding.workspace.threadProjects$).get(threadId);
  if (!project) {
    return;
  }
  const key = folderKey(project);
  const panel = get(panelSignals$);
  if (panel && key === folderKey(panel.folder)) {
    set(panel.refresh$);
  }
  const summaries = get(summaries$);
  const current = summaries.get(key);
  if (current) {
    set(summaries$, new Map(summaries).set(key, { ...current, stale: true }));
    set(syncVisibleGitFolders$);
  }
});
