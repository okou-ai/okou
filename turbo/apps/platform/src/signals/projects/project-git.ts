import { panelSearchParams$, syncRoutePanel$ } from "../route.ts";
import { command, computed, state, type Computed } from "ccstate";
import { rootSignal$ } from "../root-signal.ts";
import { animationFrame } from "signal-timers";
import { array, number, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  requestNodeFs$,
  acquireDedicatedControl$,
  fetchNodeJson,
  errorCode,
} from "../node-tunnel-transport.ts";
import { onDomEventFn } from "../utils.ts";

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
  return { revision$, reload$ };
}

// The panel owns one independent connection across file selections.
const openFolder$ = command(({ set }, folder: Folder, signal: AbortSignal) => {
  const { revision$, reload$ } = createRevision();
  const disconnected$ = state(false);

  const connect = async () => {
    const lease = await set(
      acquireDedicatedControl$,
      folder.connectionId,
      signal,
    );
    signal.throwIfAborted();
    lease.signal.addEventListener(
      "abort",
      () => {
        set(disconnected$, true);
      },
      { once: true, signal },
    );
    return lease;
  };
  const connection = Promise.allSettled([connect()]);
  async function request(path: string, lifetime: AbortSignal) {
    const [result] = await connection;
    if (result.status === "rejected") {
      return null;
    }
    lifetime.throwIfAborted();
    await result.value.ensureFresh();
    lifetime.throwIfAborted();
    return await fetchNodeJson(result.value.session, path, lifetime);
  }
  async function fileRequest(path: string, owner: AbortSignal) {
    const response = await request(path, AbortSignal.any([owner, signal]));
    return response?.status === 200 ? response.body : null;
  }
  const query = new URLSearchParams({ path: folder.path });
  async function read(): Promise<GitStatus | GitStatusError> {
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
  }
  const status$ = computed(async (get): Promise<GitStatus | GitStatusError> => {
    get(revision$);
    return get(disconnected$) ? "offline" : await read();
  });
  return { folder, status$, reload$, fileRequest };
});
export type Reader = ReturnType<typeof openFolder$.write>;

interface GitWorkspace {
  readonly projectsById$: Computed<Map<string, Project>>;
  readonly hasLocalProjects$: Computed<boolean>;
  readonly visibleGitFolders$: Computed<Promise<Map<string, Folder>>>;
  readonly threadProjects$: Computed<Map<string, Project>>;
}
const boundWorkspace$ = state<GitWorkspace | null>(null);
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
export const hasGitConsumers$ = computed((get) => {
  return get(summaries$).size > 0 || !!get(panelReader$);
});

export const gitProjectId$ = computed((get) => {
  const params = get(panelSearchParams$);
  if (params.get("pnl_type") !== "git") {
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
  ({ set }, workspace: GitWorkspace, signal: AbortSignal) => {
    set(boundWorkspace$, workspace);
    set(syncVisibleGitFolders$);
    signal.addEventListener(
      "abort",
      () => {
        set(boundWorkspace$, null);
        set(summaries$, new Map());
        set(scheduled$, false);
      },
      { once: true },
    );
  },
);

export const syncVisibleGitFolders$ = command(({ get, set }) => {
  const workspace = get(boundWorkspace$);
  const projectId = get(gitProjectId$);
  if (workspace && projectId) {
    const project = get(workspace.projectsById$).get(projectId);
    const reader = get(panelReader$);
    const binding =
      project?.connectionId && project.path ? folderKey(project) : null;
    if (binding !== (reader ? folderKey(reader.folder) : null)) {
      set(syncRoutePanel$);
    }
  }
  if (
    !workspace ||
    get(scheduled$) ||
    (!get(workspace.hasLocalProjects$) && !get(summaries$).size)
  ) {
    return;
  }
  const signal = get(rootSignal$);
  if (signal.aborted) {
    return;
  }
  set(scheduled$, true);
  animationFrame(
    onDomEventFn(async () => {
      set(scheduled$, false);
      const visible = get(workspace.visibleGitFolders$);
      const wanted = await visible;
      signal.throwIfAborted();
      if (
        workspace !== get(boundWorkspace$) ||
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
  ({ set }, folder: Folder, signal: AbortSignal) => {
    const reader = set(openFolder$, folder, signal);
    set(panelReader$, reader);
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
  async ({ get, set }, threadIds: Iterable<string>, signal: AbortSignal) => {
    const workspace = get(boundWorkspace$);
    if (!workspace || !get(hasGitConsumers$)) {
      return;
    }
    const projects = get(workspace.threadProjects$);
    const keys = new Set<string>();
    for (const threadId of threadIds) {
      const project = projects.get(threadId);
      if (project) {
        keys.add(folderKey(project));
      }
    }
    const panel = get(panelReader$);
    if (panel && keys.has(folderKey(panel.folder))) {
      set(panel.reload$);
    }
    const next = new Map(get(summaries$));
    const reads: Promise<void>[] = [];
    for (const key of keys) {
      const current = next.get(key);
      if (!current) {
        continue;
      }
      const row = { ...current };
      next.set(key, row);
      reads.push(set(readSummary$, key, row, signal));
    }
    if (reads.length) {
      set(summaries$, next);
    }
    await Promise.all(reads);
  },
);
