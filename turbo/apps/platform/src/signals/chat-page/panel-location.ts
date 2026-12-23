import { command, computed } from "ccstate";
import {
  hash$,
  historyState$,
  searchParams$,
  updateSearchParams$,
} from "../route.ts";

const THREAD_MAIL_SEARCH_PARAMS = [
  "batchId",
  "mailId",
  "mailFrom",
  "mailFilter",
  "mailQuery",
] as const;
export const PANEL_SEARCH_PARAMS = [
  "panel",
  "threadId",
  "projectId",
  "artifactId",
  "artifactSource",
  "connectionId",
  "groupId",
  "imageId",
  "attachmentId",
  "sessionId",
  "gitFile",
  "gitKind",
  "gitView",
  ...THREAD_MAIL_SEARCH_PARAMS,
] as const;

export type PanelLocation =
  | { panel: "image"; threadId: string; groupId: string; imageId: string }
  | { panel: "attachment"; threadId: string; attachmentId: string }
  | { panel: "queue" }
  | { panel: "chat"; threadId: string }
  | { panel: "git"; projectId: string }
  | {
      panel: "artifacts" | "browser" | "automations" | "computers";
      threadId?: string;
    }
  | {
      panel: "artifact";
      artifactId: string;
      threadId?: string;
      artifactSource?: "favorite";
    }
  | {
      panel: "terminal" | "desktop" | "dashboard";
      connectionId: string;
      sessionId?: string;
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
  return params.get("panel") === "chat" ? params.get("threadId") : null;
}
export const sideChatId$ = computed((get) => {
  return sideChatId(get(searchParams$));
});

export const commitPanel$ = command(({ get, set }, next: URLSearchParams) => {
  const params = get(searchParams$);
  if (
    PANEL_SEARCH_PARAMS.every((key) => {
      return next.get(key) === params.get(key);
    })
  ) {
    return;
  }
  set(updateSearchParams$, next, get(historyState$), get(hash$));
});

export const changePanel$ = command(
  ({ get, set }, location: PanelLocation | null) => {
    set(commitPanel$, panelParams(get(searchParams$), location));
  },
);
