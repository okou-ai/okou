import { parsePatch } from "diff";
import { command, computed, state } from "ccstate";
import { array, object, string, type infer as Infer } from "zod";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { monotonicNow } from "../../lib/time.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { eventDrivenChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-pane-state.ts";
import { threeColumnSidebarChatThreadScrollSignals } from "../chat-page/sidebar-chat-thread-scroll.ts";
import { pwaChatThreadScrollSignals$ } from "../okou-page/pwa-chat-list.ts";
import { acquireControl$, requestNodeFs$ } from "../node-tunnel-transport.ts";
import { dequal } from "dequal";
import { onDomEventFn, resetSignal, setLoop } from "../utils.ts";
import { gitDialogId$ } from "./project-git-dialog.ts";
import { projects$ } from "./projects.ts";

const statusSchema = object({
  branch: string().nullable(),
  oid: string().nullable(),
  files: array(object({ path: string(), xy: string().length(2) })).max(1000),
});
const textSchema = object({ text: string() });
export type GitStatus = Infer<typeof statusSchema>;
export type ChangeKind = "staged" | "unstaged" | "untracked";
export interface FileChoice {
  readonly file: string;
  readonly kind: ChangeKind;
  readonly raw: boolean;
}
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
  let reviewing: string | undefined;
  const add = (project: Project | undefined) => {
    if (project?.connectionId && project.path) {
      wanted.set(folderKey(project), {
        connectionId: project.connectionId,
        path: project.path,
      });
    }
  };
  for (const pane of [get(currentLeftThread$), get(currentRightThread$)]) {
    const target = pane && get(pane.sidebar.target$);
    if (target?.type === "project-git") {
      const p = byId.get(target.projectId);
      if (p) {
        reviewing = folderKey(p);
      }
      add(p);
    }
  }
  const id = get(gitDialogId$);
  const selected = id ? byId.get(id) : null;
  if (selected) {
    reviewing = folderKey(selected);
    add(selected);
  }
  for (const p of get(threadProjects$).values()) {
    add(p);
  }
  const foreground = new Set(wanted.keys());
  const windows = await Promise.all([
    get(threeColumnSidebarChatThreadScrollSignals.visibleProjects$),
    get(get(pwaChatThreadScrollSignals$).visibleProjects$),
  ]);
  for (const ids of windows) {
    for (const id of ids) {
      add(byId.get(id));
    }
  }
  return { wanted, foreground, reviewing };
});

const readStatus$ = command(
  async ({ set }, folder: Folder, signal: AbortSignal): Promise<Snapshot> => {
    const result = await set(
      requestNodeFs$,
      folder.connectionId,
      "/v1/fs/git/status?" +
        new URLSearchParams({ path: folder.path }).toString(),
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "node-error") {
      if (result.status === 404) {
        return "unsupported";
      }
      if (result.code === "not_repository") {
        return "notRepository";
      }
      if (result.code === "too_large") {
        return "tooLarge";
      }
      return "failed";
    }
    if (result.kind !== "ok") {
      return "offline";
    }
    const parsed = statusSchema.safeParse(result.value);
    return parsed.success ? parsed.data : "failed";
  },
);

function parseHunks(text: string) {
  // Fall back to a single preformatted block for exceptionally long patches.
  if (text.split("\n", 5001).length > 5000) {
    return [];
  }
  return parsePatch(text).flatMap((patch) => {
    return patch.hunks;
  });
}
export type GitHunks = ReturnType<typeof parseHunks>;

async function parseDetail(value: unknown, raw: boolean) {
  const { text } = await textSchema.parseAsync(value);
  return { text, hunks: raw ? [] : parseHunks(text) };
}

function createDetail(folder: Folder) {
  const detailLifetime$ = resetSignal();

  const detail$ = state<{
    choice: FileChoice;
    text?: string;
    hunks?: GitHunks;
    failed?: boolean;
  } | null>(null);
  const clearDetail$ = command(({ set }) => {
    set(detailLifetime$);
    set(detail$, null);
  });
  const select$ = command(
    async ({ set }, choice: FileChoice, owner: AbortSignal) => {
      const signal = set(detailLifetime$, owner);
      set(detail$, { choice });
      const query = new URLSearchParams({
        path: folder.path,
        file: choice.file,
        kind: choice.kind,
      });
      const result = await set(
        requestNodeFs$,
        folder.connectionId,
        "/v1/fs/git/" + (choice.raw ? "file" : "diff") + "?" + query.toString(),
        signal,
      );
      signal.throwIfAborted();
      if (result.kind !== "ok") {
        set(detail$, { choice, failed: true });
        return;
      }
      const [parsed] = await Promise.allSettled([
        parseDetail(result.value, choice.raw),
      ]);
      signal.throwIfAborted();
      set(
        detail$,
        parsed.status === "fulfilled"
          ? { choice, ...parsed.value }
          : { choice, failed: true },
      );
    },
  );
  return { detail$, select$, clearDetail$ };
}
function createReader(folder: Folder) {
  const lifetime$ = resetSignal();
  const snapshot$ = state<Snapshot | null>(null);
  const { detail$, select$, clearDetail$ } = createDetail(folder);
  const requested$ = state(true);
  const refresh$ = command(({ set }) => {
    set(clearDetail$);
    set(requested$, true);
  });
  const start$ = command(
    (
      { set, get },
      parent: AbortSignal,
      queue: Set<Folder>,
      foreground: () => boolean,
    ) => {
      const signal = set(lifetime$, parent);
      let next = 0;
      let leased = false;
      // One retained reference per live folder. The existing Control pool
      // deduplicates pending dials and active connections across directories.
      setLoop(
        async () => {
          if (!get(requested$) && monotonicNow() < next) {
            return false;
          }
          if (queue.size >= 4) {
            return false;
          }
          set(requested$, false);
          queue.add(folder);
          const fetch = async () => {
            if (!leased) {
              const [attempt] = await Promise.allSettled([
                set(acquireControl$, folder.connectionId, signal),
              ]);
              signal.throwIfAborted();
              if (attempt.status === "rejected") {
                set(snapshot$, "offline");
                next = monotonicNow() + 30_000;
                return;
              }
              leased = true;
              const closed = () => {
                leased = false;
                if (!signal.aborted) {
                  set(snapshot$, "offline");
                  set(clearDetail$);
                }
              };
              attempt.value.signal.addEventListener("abort", closed, {
                signal,
                once: true,
              });
            }
            const value = await set(readStatus$, folder, signal);
            signal.throwIfAborted();
            if (!leased) {
              return;
            }
            if (!dequal(get(snapshot$), value)) {
              set(snapshot$, value);
            }
            const previous = get(detail$);
            if (
              previous &&
              (typeof value === "string" ||
                !value.files.some((f) => {
                  return f.path === previous.choice.file;
                }))
            ) {
              set(clearDetail$);
            }
            next =
              monotonicNow() +
              (typeof value === "string"
                ? 30_000
                : foreground()
                  ? 5000
                  : 20_000);
          };
          await fetch().finally(() => {
            queue.delete(folder);
          });
          return false;
        },
        500,
        signal,
        { testIntervalMs: 100 },
      );
    },
  );
  return {
    snapshot$: computed((get) => {
      return get(snapshot$);
    }),
    detail$: computed((get) => {
      return get(detail$);
    }),
    select$,
    clearDetail$,
    refresh$,
    start$,
    stop$: command(({ set }) => {
      set(lifetime$);
      set(clearDetail$);
    }),
  };
}

export type Reader = ReturnType<typeof createReader>;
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
  const queue = new Set<Folder>();
  let foreground = new Set<string>();
  let panel: string | undefined;
  const clear = () => {
    for (const reader of readers.values()) {
      set(reader.stop$);
    }
    readers.clear();
    set(registry, new Map());
  };
  signal.addEventListener("abort", clear, { once: true });
  document.addEventListener(
    "visibilitychange",
    onDomEventFn(() => {
      if (document.hidden && readers.size) {
        clear();
      }
    }),
    { signal },
  );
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
      const targets = await demand;
      signal.throwIfAborted();
      if (document.hidden || demand !== get(demand$)) {
        return false;
      }
      foreground = targets.foreground;
      if (panel && panel !== targets.reviewing) {
        const closing = readers.get(panel);
        if (closing) {
          set(closing.clearDetail$);
        }
      }
      panel = targets.reviewing;
      let changed = false;
      for (const [key, folder] of targets.wanted) {
        if (readers.has(key)) {
          continue;
        }
        const reader = createReader(folder);
        readers.set(key, reader);
        set(reader.start$, signal, queue, () => {
          return foreground.has(key);
        });
        changed = true;
      }
      for (const [key, reader] of readers) {
        if (!targets.wanted.has(key)) {
          set(reader.stop$);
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
