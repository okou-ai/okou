import { computed, command } from "ccstate";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { bindGitWorkspace$, folderKey, type Folder } from "./project-git.ts";
import { projects$ } from "./projects.ts";
import {
  workspaceSidebarTarget$,
  activeThreadSidebar$,
} from "../chat-page/thread-sidebar-coordinator.ts";
import { eventDrivenChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-pane-state.ts";
import { threeColumnSidebarChatThreadScrollSignals } from "../chat-page/sidebar-chat-thread-scroll.ts";
import { pwaChatThreadScrollSignals$ } from "../okou-page/pwa-chat-list.ts";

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
  if (get(hasLocalProjects$)) {
    const projects = get(projectsById$);
    for (const thread of get(eventDrivenChatThreads$)) {
      const project = thread.projectId && projects.get(thread.projectId);
      if (project && project.connectionId && project.path) {
        result.set(thread.id, project);
      }
    }
  }
  return result;
});

const visibleGitFolders$ = computed(async (get) => {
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
  const threads = get(threadProjects$);
  for (const thread of [get(currentLeftThread$), get(currentRightThread$)]) {
    if (thread) {
      add(threads.get(thread.threadId));
    }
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

// The list and chat commands publish changes without importing each other's graphs.
export const setupProjectGit$ = command(({ set }, signal: AbortSignal) => {
  set(
    bindGitWorkspace$,
    { hasLocalProjects$, threadProjects$, visibleGitFolders$ },
    signal,
  );
});
