import {
  panelSearchParams$,
  replacePanelParams$,
  syncRoutePanel$,
} from "../route.ts";
import { command, computed, state, type Computed } from "ccstate";
import { animationFrame } from "signal-timers";
import { array, number, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  requestNodeFs$,
  tryAcquireDedicatedControl$,
  fetchNodeJson,
  errorCode,
} from "../node-tunnel-transport.ts";
import {
  createDeferredPromise,
  createDemandReader,
  NEVER_RESOLVED_PROMISE,
  onDomEventFn,
  resetSignal,
  setLoop,
} from "../utils.ts";
import { localCodingAgents$ } from "../external/feature-switch.ts";
import {
  bindLocalAgentWorkspace$,
  createLocalAgentPanel,
  isHostUnsupported,
  syncLocalAgentSummaryConnections$,
  type PanelTunnel,
} from "./project-local-agent.ts";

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

function createRevision() {
  const revision$ = state(0);
  const reload$ = command(({ set }) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
  });
  return {
    revision$: computed((get) => {
      return get(revision$);
    }),
    reload$,
  };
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

const openStatusReader$ = createDemandReader(
  async (
    { folder, tunnel }: { folder: Folder; tunnel: PanelTunnel },
    signal,
  ): Promise<GitStatus | GitStatusError> => {
    await tunnel.ensureFresh();
    signal.throwIfAborted();
    const query = new URLSearchParams({ path: folder.path });
    const response = await fetchNodeJson(
      tunnel.session,
      "/v1/fs/git/status?" + query.toString(),
      signal,
    );
    if (response.status === 200) {
      return statusSchema.parse(response.body);
    }
    if (response.status === 404 || response.status === 405) {
      return "unsupported";
    }
    switch (errorCode(response.body)) {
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
  },
);

type TunnelPhase = "connecting" | "connected" | "offline" | "unsupported";

async function readPanelStatus(
  phase: TunnelPhase,
  tunnel: PanelTunnel | null,
  statuses: ReturnType<typeof openStatusReader$.write> | null,
  folder: Folder,
): Promise<GitStatus | GitStatusError> {
  if (phase === "connecting") {
    return await NEVER_RESOLVED_PROMISE;
  }
  if (phase === "unsupported") {
    return "unsupported";
  }
  if (phase === "offline" || !tunnel || !statuses) {
    return "offline";
  }
  return await statuses.request({ folder, tunnel });
}

// SignalsObject factory derived from panelFolder$ via computed: owns one
// dedicated Control tunnel shared by Git status, file diffs, and svc:local-agent.
function createLocalPanelSignals(folder: Folder, localAgentsEnabled: boolean) {
  const { revision$, reload$ } = createRevision();
  const tunnelState$ = state<PanelTunnel | null>(null);
  const tunnelPhase$ = state<TunnelPhase>("connecting");
  const statusReaderState$ = state<ReturnType<
    typeof openStatusReader$.write
  > | null>(null);

  const tunnel$ = computed((get) => {
    return get(tunnelState$);
  });
  const localAgent = createLocalAgentPanel(folder.path, tunnel$);

  const runTunnelRound$ = command(
    async ({ set }, signal: AbortSignal): Promise<boolean> => {
      const acquired = await set(
        tryAcquireDedicatedControl$,
        folder.connectionId,
        signal,
      );
      signal.throwIfAborted();
      if (acquired.kind === "error") {
        set(tunnelState$, null);
        if (isHostUnsupported(acquired.error)) {
          set(tunnelPhase$, "unsupported");
          if (localAgentsEnabled) {
            set(localAgent.markUnsupported$);
          }
          return true;
        }
        set(tunnelPhase$, "offline");
        if (localAgentsEnabled) {
          set(localAgent.markOffline$);
        }
        return false;
      }
      const { lease } = acquired;
      const tunnel: PanelTunnel = {
        session: lease.session,
        ensureFresh: () => {
          return lease.ensureFresh();
        },
      };
      set(tunnelState$, tunnel);
      set(tunnelPhase$, "connected");
      if (localAgentsEnabled) {
        set(localAgent.streamOnTunnel$, tunnel, lease.signal);
      }
      await waitForSignal(lease.signal, signal).finally(() => {
        lease.release();
      });
      signal.throwIfAborted();
      set(tunnelState$, null);
      set(tunnelPhase$, "offline");
      if (localAgentsEnabled) {
        set(localAgent.markOffline$);
      }
      return false;
    },
  );

  const start$ = command(({ set }, signal: AbortSignal) => {
    set(statusReaderState$, set(openStatusReader$, signal));
    setLoop(
      async () => {
        return await set(runTunnelRound$, signal);
      },
      5000,
      signal,
    );
  });

  const firstStatus$ = computed(
    async (get): Promise<GitStatus | GitStatusError> => {
      return await readPanelStatus(
        get(tunnelPhase$),
        get(tunnelState$),
        get(statusReaderState$),
        folder,
      );
    },
  );

  const status$ = computed(async (get): Promise<GitStatus | GitStatusError> => {
    const revision = get(revision$);
    if (revision === 0) {
      return await get(firstStatus$);
    }
    return await readPanelStatus(
      get(tunnelPhase$),
      get(tunnelState$),
      get(statusReaderState$),
      folder,
    );
  });

  const initialTab$ = computed(async (get): Promise<LocalPanelTab> => {
    if (!localAgentsEnabled) {
      return "changes";
    }
    const status = await get(firstStatus$);
    const clean =
      status === "notRepository" ||
      (typeof status === "object" && status.count === 0);
    if (!clean) {
      return "changes";
    }
    const hasAgents = get(localAgent.firstAgentHasSessions$);
    if (hasAgents === null) {
      return await NEVER_RESOLVED_PROMISE;
    }
    return hasAgents ? "agents" : "changes";
  });

  return {
    folder,
    tunnel$,
    status$,
    reload$,
    initialTab$,
    localAgent,
    start$,
  };
}

export type Reader = Omit<ReturnType<typeof createLocalPanelSignals>, "start$">;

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
  return folder
    ? createLocalPanelSignals(folder, get(localCodingAgents$))
    : null;
});
export const gitPanelReader$ = computed((get): Reader | null => {
  return get(panelSignals$);
});
const hasGitConsumers$ = computed((get) => {
  return get(summaries$).size > 0 || !!get(panelFolder$);
});

export type LocalPanelTab = "changes" | "agents";

export const gitProjectId$ = computed((get) => {
  const params = get(panelSearchParams$);
  if (params.get("pnl_type") !== "local") {
    return null;
  }
  return params.get("pnl_projectId");
});

export const explicitLocalTab$ = computed((get): LocalPanelTab | null => {
  const value = get(panelSearchParams$).get("pnl_localTab");
  return value === "changes" || value === "agents" ? value : null;
});

export const selectLocalTab$ = command(({ get, set }, tab: LocalPanelTab) => {
  const params = new URLSearchParams(get(panelSearchParams$));
  params.set("pnl_localTab", tab);
  set(replacePanelParams$, params);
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
    set(bindLocalAgentWorkspace$, bindingSignal);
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
      set(
        syncLocalAgentSummaryConnections$,
        get(localCodingAgents$)
          ? [...wanted.values()].map((folder) => {
              return folder.connectionId;
            })
          : [],
        signal,
      );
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
