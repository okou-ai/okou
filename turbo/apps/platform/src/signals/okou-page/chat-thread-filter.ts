import { syncVisibleGitFolders$ } from "../projects/project-git.ts";
import { command, computed, state } from "ccstate";

export type ChatThreadFilter = "unarchived" | "all" | "unread" | "muted";
const selectedFilter$ = state<ChatThreadFilter>("unarchived");

export const chatThreadFilter$ = computed((get) => {
  return get(selectedFilter$);
});
export const setChatThreadFilter$ = command(
  ({ set }, filter: ChatThreadFilter) => {
    set(selectedFilter$, filter);
    set(syncVisibleGitFolders$);
  },
);
