import { activeRoute$ } from "../active-route.ts";
import { pathParams$, searchParams$ } from "../route.ts";
import { command, computed, state, type Computed } from "ccstate";
import { rootSignal$ } from "../root-signal.ts";
import { animationFrame } from "signal-timers";
import { array, number, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  acquireControl$,
  fetchNodeJson,
  errorCode,
} from "../node-tunnel-transport.ts";
import { onDomEventFn, resetSignal } from "../utils.ts";

const headSchema = object({
  branch: string().nullable(),
  oid: string().nullable(),
});
const summarySchema = headSchema.extend({
  count: number().int().nonnegative(),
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
type Snapshot<T> =
  T | "offline" | "failed" | "unsupported" | "notRepository" | "tooLarge";
export interface Folder {
  readonly connectionId: string;
  readonly path: string;
}

export function folderKey(project: Project) {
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

// One lease per visible folder. The existing Control pool shares the dial by device.
const openFolder$ = command(({ set }, folder: Folder, parent: AbortSignal) => {
  const { revision$, reload$ } = createRevision();
  const lifetime$ = resetSignal();
  const disconnected$ = state(false);

  const signal = set(lifetime$, parent);
  const connect = async () => {
    const lease = await set(acquireControl$, folder.connectionId, signal);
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
  async function read<T>(
    operation: "summary" | "status",
    schema: { parse: (data: unknown) => T },
  ): Promise<Snapshot<T>> {
    const response = await request(
      "/v1/fs/git/" + operation + "?" + query.toString(),
      signal,
    );
    if (!response) {
      return "offline";
    }
    if (response.status === 200) {
      return schema.parse(response.body);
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
  const summary$ = computed(async (get): Promise<Snapshot<GitSummary>> => {
    get(revision$);
    return get(disconnected$)
      ? "offline"
      : await read("summary", summarySchema);
  });
  const status$ = computed(async (get): Promise<Snapshot<GitStatus>> => {
    get(revision$);
    return get(disconnected$) ? "offline" : await read("status", statusSchema);
  });
  return { folder, summary$, status$, reload$, lifetime$, fileRequest };
});
export type Reader = ReturnType<typeof openFolder$.write>;

interface GitWorkspace {
  readonly hasLocalProjects$: Computed<boolean>;
  readonly visibleGitFolders$: Computed<Promise<Map<string, Folder>>>;
  readonly threadProjects$: Computed<Map<string, Project>>;
}
const boundWorkspace$ = state<GitWorkspace | null>(null);
const workspace$ = computed((get) => {
  const inputs = get(boundWorkspace$);
  return (
    inputs && {
      ...inputs,
      readers$: state<ReadonlyMap<string, Reader>>(new Map()),
      scheduled$: state(false),
    }
  );
});

export const gitProjectId$ = computed((get) => {
  const params = get(searchParams$);
  if (params.get("panel") !== "git") {
    return null;
  }
  const route = get(activeRoute$);
  const path = get(pathParams$);
  if (route === "project" && typeof path?.projectId === "string") {
    return path.projectId;
  }
  if (route !== "chat") {
    return null;
  }
  const explicit = params.get("projectId");
  if (explicit) {
    return explicit;
  }
  const workspace = get(boundWorkspace$);
  return workspace && typeof path?.threadId === "string"
    ? (get(workspace.threadProjects$).get(path.threadId)?.id ?? null)
    : null;
});

export const gitReaders$ = computed((get): ReadonlyMap<string, Reader> => {
  const workspace = get(workspace$);
  return workspace ? get(workspace.readers$) : new Map();
});

export const bindGitWorkspace$ = command(
  ({ get, set }, workspace: GitWorkspace, signal: AbortSignal) => {
    set(boundWorkspace$, workspace);
    set(syncVisibleGitFolders$);
    signal.addEventListener(
      "abort",
      () => {
        if (get(boundWorkspace$) === workspace) {
          set(boundWorkspace$, null);
        }
      },
      { once: true },
    );
  },
);

// Only changes to the visible window own leases. Batch writes from the same
// layout frame, e.g. closing the old pane and installing the new one.
export const syncVisibleGitFolders$ = command(({ get, set }) => {
  const workspace = get(workspace$);
  if (
    !workspace ||
    get(workspace.scheduled$) ||
    (!get(workspace.hasLocalProjects$) && !get(workspace.readers$).size)
  ) {
    return;
  }
  const signal = get(rootSignal$);
  if (signal.aborted) {
    return;
  }
  set(workspace.scheduled$, true);
  animationFrame(
    onDomEventFn(async () => {
      set(workspace.scheduled$, false);
      const visible = get(workspace.visibleGitFolders$);
      const wanted = await visible;
      signal.throwIfAborted();
      if (
        workspace !== get(workspace$) ||
        visible !== get(workspace.visibleGitFolders$)
      ) {
        return;
      }
      const previous = get(workspace.readers$);
      const next = new Map<string, Reader>();
      let changed = false;
      for (const [key, folder] of wanted) {
        const current = previous.get(key);
        next.set(key, current ?? set(openFolder$, folder, signal));
        changed ||= !current;
      }
      for (const [key, reader] of previous) {
        if (!next.has(key)) {
          set(reader.lifetime$);
          changed = true;
        }
      }
      if (changed) {
        set(workspace.readers$, next);
      }
    }),
    { signal },
  );
});

// Invalidate only live directories. A background run must never dial a device.
export const reloadThreadGit$ = command(
  ({ get, set }, threadIds: Iterable<string>) => {
    const readers = get(gitReaders$);
    const workspace = get(workspace$);
    if (!workspace || !readers.size) {
      return;
    }
    const projects = get(workspace.threadProjects$);
    const changed = new Set<Reader>();
    for (const threadId of threadIds) {
      const project = projects.get(threadId);
      const reader = project && readers.get(folderKey(project));
      if (reader) {
        changed.add(reader);
      }
    }
    for (const reader of changed) {
      set(reader.reload$);
    }
  },
);
