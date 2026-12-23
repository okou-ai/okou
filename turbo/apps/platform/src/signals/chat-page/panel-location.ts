import { computed } from "ccstate";
import { panelSearchParams$, withoutPanel } from "../route.ts";

// Register only parameters that replace an owner. A new file, mail selection
// or device tab must leave its enclosing panel alive.
export const panelOwnerKeys = {
  image: ["threadId", "groupId"],
  chat: ["threadId"],
  git: ["projectId"],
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
  terminal: ["connectionId", "projectId"],
  desktop: ["connectionId", "projectId"],
  dashboard: ["connectionId", "projectId"],
} as const;
export function isPanel(id: string | null): id is keyof typeof panelOwnerKeys {
  return id !== null && Object.hasOwn(panelOwnerKeys, id);
}

export function panelParams(
  params: URLSearchParams,
  fields: { type: keyof typeof panelOwnerKeys } & Record<
    string,
    string | undefined
  >,
) {
  const next = withoutPanel(params);
  for (const [key, value] of Object.entries(fields)) {
    if (value !== undefined) {
      next.set("pnl_" + key, value);
    }
  }
  return next;
}

export function sideChatId(params: URLSearchParams) {
  return params.get("pnl_type") === "chat" ? params.get("pnl_threadId") : null;
}
export const sideChatId$ = computed((get) => {
  return sideChatId(get(panelSearchParams$));
});
