import { panelSearchParams$, syncRoutePanel$ } from "../route.ts";
import { command, computed, state, type Computed } from "ccstate";
import { animationFrame } from "signal-timers";
import { array, number, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  ControlRefused,
  requestNodeFs$,
  tryAcquireDedicatedControl$,
  readNodeFs$,
  type NodeFsTunnel,
  type NodeTunnelOutcome,
} from "../node-tunnel-transport.ts";
import {
  createDeferredPromise,
  detach,
  Reason,
  onDomEventFn,
  resetSignal,
  setLoop,
} from "../utils.ts";

import {
  gitSelection$,
  hasChange,
  loadGitDetail$,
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

function waitForSignal(target: AbortSignal, owner: AbortSignal): Promise<void> {
  if (target.aborted) {
    return Promise.resolve();
  }
  const done = createDeferredPromise<void>({ rejection: "owner" }, owner);
  target.addEventListener(
    "abort",
    () => {
      if (!owner.aborted) {
        done.resolve();
      }
    },
    { once: true, signal: owner },
  );
  return done.promise;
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
  const tunnel$ = state<NodeFsTunnel | null>(null);
  const status$ = state<GitStatus | GitStatusError | null>(null);
  const refreshing$ = state(false);
  type Preview = Awaited<ReturnType<typeof loadGitDetail$.write>>;
  const preview$ = state<Preview | undefined>(undefined);
  const resetStatus$ = resetSignal();
  const resetFile$ = resetSignal();

  const readFile$ = command(async ({ get, set }, signal: AbortSignal) => {
    const choice = get(gitSelection$);
    const status = get(status$);
    const tunnel = get(tunnel$);
    if (!choice || !status || get(refreshing$)) {
      return;
    }
    if (!tunnel || typeof status === "string" || !hasChange(status, choice)) {
      set(preview$, null);
      return;
    }
    const result = await set(
      loadGitDetail$,
      tunnel,
      folder.path,
      choice,
      signal,
    );
    signal.throwIfAborted();
    set(preview$, result);
  });
  const select$ = command(({ set }, changed: boolean) => {
    const signal = set(resetFile$);
    // Refreshing the same file keeps its patch visible until the next one arrives.
    if (changed) {
      set(preview$, undefined);
    }
    detach(set(readFile$, signal), Reason.Daemon, "Read selected Git file");
  });
  const readStatus$ = command(
    async ({ set }, tunnel: NodeFsTunnel, signal: AbortSignal) => {
      const query = new URLSearchParams({ path: folder.path });
      const path = "/v1/fs/git/status?" + query.toString();
      const result = await set(readNodeFs$, tunnel, path, signal);
      signal.throwIfAborted();
      set(status$, parseGitStatus(result));
      set(refreshing$, false);
      set(select$, false);
    },
  );
  const reload$ = command(({ get, set }) => {
    const tunnel = get(tunnel$);
    if (tunnel) {
      set(resetFile$);
      set(refreshing$, true);
      const signal = set(resetStatus$);
      detach(
        set(readStatus$, tunnel, signal),
        Reason.Daemon,
        "Read Git status",
      );
    }
  });
  const disconnect$ = command(({ set }, reason: GitStatusError) => {
    set(resetFile$);
    set(resetStatus$);
    set(tunnel$, null);
    set(refreshing$, false);
    set(status$, reason);
    set(preview$, null);
  });
  const runTunnelRound$ = command(
    async ({ set }, signal: AbortSignal): Promise<boolean> => {
      const acquired = await set(
        tryAcquireDedicatedControl$,
        folder.connectionId,
        signal,
      );
      signal.throwIfAborted();
      if (acquired.kind === "error") {
        const unsupported = isHostUnsupported(acquired.error);
        set(disconnect$, unsupported ? "unsupported" : "offline");
        return unsupported;
      }
      const { lease } = acquired;
      set(tunnel$, { session: lease.session, ensureFresh: lease.ensureFresh });
      set(reload$);
      await waitForSignal(lease.signal, signal).finally(() => {
        lease.release();
      });
      signal.throwIfAborted();
      set(disconnect$, "offline");
      return false;
    },
  );

  const start$ = command(({ set }, signal: AbortSignal) => {
    const close = () => {
      set(disconnect$, "offline");
    };
    signal.addEventListener("abort", close, { once: true });
    setLoop(
      async () => {
        return await set(runTunnelRound$, signal);
      },
      5000,
      signal,
    );
  });

  return {
    folder,
    status$: computed((get) => {
      const status = get(status$);
      return { status, loading: status === null || get(refreshing$) };
    }),
    detail$: computed((get) => {
      return get(preview$);
    }),
    reload$,
    select$,
    start$,
  };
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
}
const summaries$ = state<ReadonlyMap<string, SummaryRow>>(new Map());
export const gitSummaries$ = computed((get) => {
  return get(summaries$);
});
const scheduled$ = state(false);
const panelFolder$ = state<Folder | null>(null);
const panelSignals$ = computed((get) => {
  const folder = get(panelFolder$);
  return folder ? createLocalPanelSignals(folder) : null;
});
export const gitPanelStatus$ = computed((get) => {
  const panel = get(panelSignals$);
  return panel ? get(panel.status$) : null;
});
export const gitDetail$ = computed((get) => {
  const panel = get(panelSignals$);
  return panel ? get(panel.detail$) : undefined;
});
export const selectGitDetail$ = command(({ get, set }) => {
  const panel = get(panelSignals$);
  if (panel) {
    set(panel.select$, true);
  }
});
const hasGitConsumers$ = computed((get) => {
  return get(summaries$).size > 0 || !!get(panelFolder$);
});

export const gitProjectId$ = computed((get) => {
  const params = get(panelSearchParams$);
  if (params.get("pnl_type") !== "local") {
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
      project?.connectionId && project.path ? folderKey(project) : null;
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
        const row = current ?? { folder };
        next.set(key, row);
        if (!current) {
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

export const setupGitPanel$ = command(
  ({ get, set }, folder: Folder, signal: AbortSignal) => {
    set(panelFolder$, folder);
    const panel = get(panelSignals$);
    if (panel) {
      set(panel.start$, signal);
    }
    signal.addEventListener(
      "abort",
      () => {
        if (get(panelFolder$) === folder) {
          set(panelFolder$, null);
        }
      },
      { once: true },
    );
  },
);

export const reloadThreadGit$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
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
      set(panel.reload$);
    }
    const summaries = get(summaries$);
    const current = summaries.get(key);
    if (current) {
      const row = { ...current };
      set(summaries$, new Map(summaries).set(key, row));
      await set(
        readSummary$,
        key,
        row,
        AbortSignal.any([signal, binding.signal]),
      );
    }
  },
);
