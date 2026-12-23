import { command, computed, state } from "ccstate";
import { array, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  workspaceSidebarTarget$,
  activeThreadSidebar$,
} from "../chat-page/thread-sidebar-coordinator.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { eventDrivenChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-pane-state.ts";
import { threeColumnSidebarChatThreadScrollSignals } from "../chat-page/sidebar-chat-thread-scroll.ts";
import { pwaChatThreadScrollSignals$ } from "../okou-page/pwa-chat-list.ts";
import {
  acquireControl$,
  fetchNodeJson,
  errorCode,
} from "../node-tunnel-transport.ts";
import {
  detach,
  Reason,
  onDomEventFn,
  resetSignal,
  setLoop,
} from "../utils.ts";
import { projects$ } from "./projects.ts";

const statusSchema = object({
  branch: string().nullable(),
  oid: string().nullable(),
  files: array(object({ path: string(), xy: string().length(2) })).max(1000),
});
export type GitStatus = Infer<typeof statusSchema>;
type Snapshot =
  | GitStatus
  | "offline"
  | "failed"
  | "unsupported"
  | "notRepository"
  | "tooLarge";
interface Folder {
  readonly connectionId: string;
  readonly path: string;
}

export function folderKey(project: Project) {
  return JSON.stringify([project.connectionId, project.path]);
}

const projectsById$ = computed((get) => {
  return new Map(
    get(projects$).map((p) => {
      return [p.id, p];
    }),
  );
});
const hasLocalProjects$ = computed((get) => {
  return get(projects$).some((p) => {
    return p.connectionId && p.path;
  });
});
export const threadProjects$ = computed((get) => {
  const result = new Map<string, Project>();
  const projects = get(projectsById$);
  for (const thread of [get(currentLeftThread$), get(currentRightThread$)]) {
    if (!thread) {
      continue;
    }
    const id = get(eventDrivenChatThreads$).find((row) => {
      return row.id === thread.threadId;
    })?.projectId;
    const project = id && projects.get(id);
    if (project && project.connectionId && project.path) {
      result.set(thread.threadId, project);
    }
  }
  return result;
});
const demand$ = computed(async (get) => {
  const wanted = new Map<string, Folder>();
  const byId = get(projectsById$);

  const add = (project: Project | undefined) => {
    if (project?.connectionId && project.path) {
      wanted.set(folderKey(project), {
        connectionId: project.connectionId,
        path: project.path,
      });
    }
  };
  const target =
    get(activeThreadSidebar$)?.target ?? get(workspaceSidebarTarget$);
  if (target?.type === "project-git") {
    add(byId.get(target.projectId));
  }
  for (const p of get(threadProjects$).values()) {
    add(p);
  }

  const windows = await Promise.all([
    get(threeColumnSidebarChatThreadScrollSignals.visibleProjects$),
    get(get(pwaChatThreadScrollSignals$).visibleProjects$),
  ]);
  for (const ids of windows) {
    for (const id of ids) {
      add(byId.get(id));
    }
  }
  return wanted;
});

// A directory holds one lease while any visible row, active chat or panel needs
// it. The Control pool shares both the pending dial and the session by device.
const openReader$ = command(({ set }, folder: Folder, parent: AbortSignal) => {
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
  function fileRequest(path: string, owner: AbortSignal) {
    const lifetime = AbortSignal.any([owner, signal]);
    return async () => {
      const [result] = await connection;
      if (result.status === "rejected") {
        throw result.reason;
      }
      const lease = result.value;
      await lease.ensureFresh();
      lifetime.throwIfAborted();
      const response = await fetchNodeJson(lease.session, path, lifetime);
      return response.status === 200 ? response.body : null;
    };
  }
  const query = new URLSearchParams({ path: folder.path });
  const readStatus = async () => {
    const [result] = await connection;
    if (result.status === "rejected") {
      return null;
    }
    return await fetchNodeJson(
      result.value.session,
      "/v1/fs/git/status?" + query.toString(),
      signal,
    );
  };
  const snapshot$ = computed(async (get): Promise<Snapshot> => {
    if (get(disconnected$)) {
      return "offline";
    }
    const result = await readStatus();
    if (!result) {
      return "offline";
    }
    if (result.status === 200) {
      return statusSchema.parse(result.body);
    }
    if (result.status === 404) {
      return "unsupported";
    }
    switch (errorCode(result.body)) {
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
  });
  return { folder, snapshot$, lifetime$, fileRequest };
});
export type Reader = ReturnType<typeof openReader$.write>;

const registry$ = computed((get) => {
  get(authenticatedSessionKey$);
  return state<ReadonlyMap<string, Reader>>(new Map());
});
export const gitReaders$ = computed((get) => {
  return get(get(registry$));
});

export const setupProjectGit$ = command(({ get, set }, signal: AbortSignal) => {
  const registry = get(registry$);
  const readers = new Map<string, Reader>();
  let previous: ReturnType<typeof demand$.read> | undefined;
  const clear = () => {
    previous = undefined;
    for (const reader of readers.values()) {
      set(reader.lifetime$);
    }
    readers.clear();
    set(registry, new Map());
  };
  signal.addEventListener("abort", clear, { once: true });
  document.addEventListener(
    "visibilitychange",
    onDomEventFn(() => {
      if (document.hidden) {
        clear();
      }
    }),
    { signal },
  );
  // Reconcile only changes to the virtual window. No periodic Git requests.
  setLoop(
    async () => {
      if (get(registry$) !== registry) {
        clear();
        return true;
      }
      if (document.hidden || !get(hasLocalProjects$)) {
        if (readers.size) {
          clear();
        }
        return false;
      }
      const demand = get(demand$);
      if (previous === demand) {
        return false;
      }
      const wanted = await demand;
      signal.throwIfAborted();
      if (document.hidden || demand !== get(demand$)) {
        return false;
      }
      previous = demand;
      let changed = false;
      for (const [key, folder] of wanted) {
        if (!readers.has(key)) {
          const reader = set(openReader$, folder, signal);
          readers.set(key, reader);
          detach(get(reader.snapshot$), Reason.Daemon);
          changed = true;
        }
      }
      for (const [key, reader] of readers) {
        if (!wanted.has(key)) {
          set(reader.lifetime$);
          readers.delete(key);
          changed = true;
        }
      }
      if (changed) {
        set(registry, new Map(readers));
      }
      return false;
    },
    500,
    signal,
    { testIntervalMs: 100 },
  );
});
