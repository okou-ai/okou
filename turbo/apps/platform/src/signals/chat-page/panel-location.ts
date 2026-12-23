import { syncGitDetail$ } from "../projects/project-git-review.ts";
import { command, computed } from "ccstate";
import {
  hash$,
  historyState$,
  pathParams$,
  searchParams$,
  updateSearchParams$,
} from "../route.ts";
import { resetSignal } from "../utils.ts";
import { syncVisibleGitFolders$ } from "../projects/project-git.ts";

const THREAD_MAIL_SEARCH_PARAMS = [
  "mailThread",
  "mailView",
  "mailId",
  "mailFrom",
  "mailFilter",
  "mailQuery",
  "mailBatch",
] as const;
export const PANEL_SEARCH_PARAMS = [
  "panel",
  "threadId",
  "projectId",
  "artifactId",
  "connectionId",
  "gitFile",
  "gitKind",
  "gitView",
  ...THREAD_MAIL_SEARCH_PARAMS,
] as const;

export type PanelLocation =
  | { panel: "queue" }
  | { panel: "chat"; threadId: string }
  | { panel: "git"; projectId?: string }
  | {
      panel:
        "artifacts" | "browser" | "automations" | "computers" | "attachment";
      threadId?: string;
    }
  | { panel: "artifact"; artifactId: string; threadId?: string }
  | {
      panel: "terminal" | "desktop" | "dashboard";
      connectionId: string;
      projectId?: string;
      threadId?: string;
    };

export function withoutPanel(params: URLSearchParams) {
  const next = new URLSearchParams(params);
  for (const key of PANEL_SEARCH_PARAMS) {
    next.delete(key);
  }
  return next;
}
export function panelParams(
  params: URLSearchParams,
  location: PanelLocation | null,
) {
  const next = withoutPanel(params);
  if (location) {
    for (const [key, value] of Object.entries(location)) {
      if (value !== undefined) {
        next.set(key, value);
      }
    }
  }
  return next;
}

export function sideChatId(params: URLSearchParams) {
  if (params.get("panel") === "mail" && params.get("mailView") === "list") {
    return params.get("mailThread");
  }
  return params.get("panel") === "chat" ? params.get("threadId") : null;
}
export const sideChatId$ = computed((get) => {
  return sideChatId(get(searchParams$));
});

// A thread-backed tool can retain its origin until the tool closes.
// Git is project-owned and never needs the secondary transcript.
export const resetPanelThread$ = resetSignal();
export const commitPanel$ = command(({ get, set }, next: URLSearchParams) => {
  const params = get(searchParams$);
  if (
    PANEL_SEARCH_PARAMS.every((key) => {
      return next.get(key) === params.get(key);
    })
  ) {
    return;
  }
  const owner = next.get("threadId") ?? next.get("mailThread");
  if (!owner || owner === get(pathParams$)?.threadId) {
    set(resetPanelThread$);
  }
  set(updateSearchParams$, next, get(historyState$), get(hash$));
  set(syncGitDetail$);
  set(syncVisibleGitFolders$);
});

export const changePanel$ = command(
  ({ get, set }, location: PanelLocation | null) => {
    set(commitPanel$, panelParams(get(searchParams$), location));
  },
);
