import { command, computed, state } from "ccstate";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { workspacePanelToggleEnabled$ } from "../external/feature-switch.ts";
import { mobileChatViewport$ } from "../okou-page/pwa-navigation.ts";
import { panelRouteParams$, panelSearchParams$ } from "../route.ts";

// Register only parameters that replace an owner. A new file, mail selection
// or device tab must leave its enclosing panel alive.
export const panelOwnerKeys = {
  start: [],
  image: ["threadId", "groupId"],
  chat: ["threadId"],
  local: ["projectId"],
  mail: ["threadId"],
  mails: ["threadId"],
  "mail-batch": ["threadId"],
  browser: ["threadId"],
  artifacts: ["threadId"],
  artifact: ["threadId", "artifactId", "artifactSource"],
  attachment: ["threadId", "attachmentId"],
  computers: ["threadId"],
  automations: ["threadId"],
  queue: [],
  agent: ["connectionId", "projectId"],
  terminal: ["connectionId", "projectId"],
  desktop: ["connectionId", "projectId"],
  dashboard: ["connectionId", "projectId"],
} as const;
export function isPanel(id: string | null): id is keyof typeof panelOwnerKeys {
  return id !== null && Object.hasOwn(panelOwnerKeys, id);
}

interface PanelSession {
  readonly key: string;
  readonly signal: AbortSignal;
  readonly selection: string;
}

const session$ = state<PanelSession | null>(null);
export const panelSession$ = computed((get) => {
  return get(session$);
});
export const setPanelSession$ = command(
  ({ set }, session: PanelSession | null) => {
    set(session$, session);
  },
);

export const panelCollapsed$ = computed((get) => {
  const params = get(panelRouteParams$);
  return (
    !get(mobileChatViewport$) &&
    isPanel(params.get("pnl_type")) &&
    params.get("pnl_collapsed") === "1"
  );
});

export function panelParams(
  fields: { type: keyof typeof panelOwnerKeys } & Record<
    string,
    string | undefined
  >,
) {
  const next = new URLSearchParams();
  for (const [key, value] of Object.entries(fields)) {
    if (value !== undefined) {
      next.set("pnl_" + key, value);
    }
  }
  return next;
}

// The guide follows the current chat, even when navigation retains the panel.
export const panelStartThreadId$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_type") === "start" &&
    get(workspacePanelToggleEnabled$)
    ? get(currentChatThreadId$)
    : null;
});

export function sideChatId(params: URLSearchParams) {
  return params.get("pnl_type") === "chat" ? params.get("pnl_threadId") : null;
}
export const sideChatId$ = computed((get) => {
  return sideChatId(get(panelSearchParams$));
});
