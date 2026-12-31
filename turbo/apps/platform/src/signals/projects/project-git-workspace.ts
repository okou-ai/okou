import { selectedGitFolder$ } from "../remote-node.ts";
import { computed, command } from "ccstate";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { bindGitWorkspace$, folderKey, type Folder } from "./project-git.ts";
import { selectedProjectId$ } from "./project-navigation.ts";
import { projects$ } from "./projects.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";

import { eventDrivenChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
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
    return p.deviceId && p.path;
  });
});
export const threadProjects$ = computed((get) => {
  const result = new Map<string, Project>();
  if (get(hasLocalProjects$)) {
    const projects = get(projectsById$);
    for (const thread of get(eventDrivenChatThreads$)) {
      const project = thread.projectId && projects.get(thread.projectId);
      if (project && project.deviceId && project.path) {
        result.set(thread.id, project);
      }
    }
  }
  return result;
});

export const currentLocalProjectId$ = computed((get) => {
  const threadId = get(currentChatThreadId$);
  if (threadId) {
    return get(threadProjects$).get(threadId)?.id ?? null;
  }
  const id = get(selectedProjectId$);
  const project = id && get(projectsById$).get(id);
  return project && project.deviceId && project.path ? project.id : null;
});

const visibleGitFolders$ = computed(async (get) => {
  const wanted = new Map<string, Folder>();
  const byId = get(projectsById$);

  const add = (project: Project | undefined) => {
    if (project?.deviceId && project.path) {
      wanted.set(folderKey(project), {
        deviceId: project.deviceId,
        path: project.path,
      });
    }
  };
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
    {
      hasLocalProjects$,
      threadProjects$,
      visibleGitFolders$,
      selectedGitFolder$,
    },
    signal,
  );
});
