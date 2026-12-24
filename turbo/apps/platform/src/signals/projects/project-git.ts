import {
  panelSearchParams$,
  replacePanelParams$,
  syncRoutePanel$,
} from "../route.ts";
import { command, computed, state, type Computed } from "ccstate";
import { animationFrame } from "signal-timers";
import { array, number, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import {
  requestNodeFs$,
  acquireDedicatedControl$,
  fetchNodeJson,
  errorCode,
} from "../node-tunnel-transport.ts";
import {
  createDemandReader,
  detach,
  onDomEventFn,
  Reason,
  resetSignal,
} from "../utils.ts";
import {
  bindLocalAgentWorkspace$,
  createLocalAgentPanel,
  syncLocalAgentSummaryConnections$,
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

type GitRequest = (
  path: string,
  signal: AbortSignal,
) => Promise<Awaited<ReturnType<typeof fetchNodeJson>> | null>;

const openStatusReader$ = createDemandReader(
  async (
    { folder, request }: { folder: Folder; request: GitRequest },
    signal,
  ): Promise<GitStatus | GitStatusError> => {
    const query = new URLSearchParams({ path: folder.path });
    const response = await request(
      "/v1/fs/git/status?" + query.toString(),
      signal,
    );
    if (!response) {
      return "offline";
    }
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

function createInitialTab() {
  const resolved$ = state<LocalPanelTab | null>(null);
  const gitState$ = state<"pending" | "dirty" | "clean">("pending");
  const agentState$ = state<"pending" | "active" | "empty">("pending");
  const evaluate$ = command(({ get, set }) => {
    if (get(resolved$) !== null) {
      return;
    }
    const git = get(gitState$);
    if (git === "dirty") {
      set(resolved$, "changes");
      return;
    }
    const agent = get(agentState$);
    if (git === "clean" && agent !== "pending") {
      set(resolved$, agent === "active" ? "agents" : "changes");
    }
  });
  const recordGit$ = command(({ set }, status: GitStatus | GitStatusError) => {
    const clean =
      status === "notRepository" ||
      (typeof status === "object" && status.count === 0);
    set(gitState$, clean ? "clean" : "dirty");
    set(evaluate$);
  });
  const recordAgent$ = command(({ set }, hasSessions: boolean) => {
    set(agentState$, hasSessions ? "active" : "empty");
    set(evaluate$);
  });
  return {
    initialTab$: computed((get) => {
      return get(resolved$);
    }),
    recordGit$,
    recordAgent$,
  };
}

// The panel owns one independent connection across file selections.
const openFolder$ = command(({ set }, folder: Folder, signal: AbortSignal) => {
  const { revision$, reload$ } = createRevision();
  const { initialTab$, recordGit$, recordAgent$ } = createInitialTab();
  const disconnected$ = state(false);

  const connect = async () => {
    const lease = await set(
      acquireDedicatedControl$,
      folder.connectionId,
      signal,
    );
    signal.throwIfAborted();
    set(disconnected$, false);
    lease.signal.addEventListener(
      "abort",
      () => {
        set(disconnected$, true);
      },
      { once: true, signal },
    );
    return lease;
  };
  type Lease = Awaited<ReturnType<typeof connect>>;
  let connection: Promise<[PromiseSettledResult<Lease>]> | null = null;
  const ensureLease = async () => {
    if (connection) {
      const [existing] = await connection;
      if (existing.status === "fulfilled" && !existing.value.signal.aborted) {
        return existing.value;
      }
    }
    const next = Promise.allSettled([connect()]);
    connection = next;
    const [result] = await next;
    if (result.status === "rejected") {
      if (connection === next) {
        connection = null;
      }
      return null;
    }
    return result.value;
  };
  async function getSession(
    owner: AbortSignal,
  ): Promise<NodeTunnelSession | null> {
    const lease = await ensureLease();
    if (!lease) {
      return null;
    }
    const lifetime = AbortSignal.any([owner, signal]);
    lifetime.throwIfAborted();
    await lease.ensureFresh();
    lifetime.throwIfAborted();
    return lease.session;
  }
  async function request(path: string, lifetime: AbortSignal) {
    const lease = await ensureLease();
    if (!lease) {
      return null;
    }
    lifetime.throwIfAborted();
    await lease.ensureFresh();
    lifetime.throwIfAborted();
    return await fetchNodeJson(lease.session, path, lifetime);
  }
  async function fileRequest(path: string, owner: AbortSignal) {
    const response = await request(path, AbortSignal.any([owner, signal]));
    return response?.status === 200 ? response.body : null;
  }
  const statuses = set(openStatusReader$, signal);
  const status$ = computed(async (get): Promise<GitStatus | GitStatusError> => {
    get(revision$);
    const result = get(disconnected$)
      ? ("offline" as const)
      : await statuses.request({ folder, request });
    return result;
  });
  const localAgent = createLocalAgentPanel(
    folder.connectionId,
    folder.path,
    getSession,
    recordAgent$,
  );
  set(localAgent.start$, signal);
  return {
    folder,
    status$,
    reload$,
    fileRequest,
    initialTab$,
    localAgent,
    recordGit$,
  };
});
export type Reader = Omit<ReturnType<typeof openFolder$.write>, "recordGit$">;

const syncInitialGitTab$ = command(
  async (
    { get, set },
    reader: ReturnType<typeof openFolder$.write>,
    signal: AbortSignal,
  ) => {
    const status = await get(reader.status$);
    signal.throwIfAborted();
    set(reader.recordGit$, status);
  },
);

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
const panelReader$ = state<Reader | null>(null);
export const gitPanelReader$ = computed((get) => {
  return get(panelReader$);
});
const hasGitConsumers$ = computed((get) => {
  return get(summaries$).size > 0 || !!get(panelReader$);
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
    const reader = get(panelReader$);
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
        [...wanted.values()].map((folder) => {
          return folder.connectionId;
        }),
        signal,
      );
      await Promise.all(reads);
    }),
    { signal },
  );
});

export const setupGitPanel$ = command(
  ({ set }, folder: Folder, signal: AbortSignal) => {
    const reader = set(openFolder$, folder, signal);
    set(panelReader$, reader);
    detach(set(syncInitialGitTab$, reader, signal), Reason.Daemon);
    signal.addEventListener(
      "abort",
      () => {
        set(panelReader$, null);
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
    const panel = get(panelReader$);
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
