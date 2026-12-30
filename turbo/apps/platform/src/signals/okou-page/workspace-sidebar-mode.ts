import { computed } from "ccstate";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { mobileChatViewport$ } from "./pwa-navigation.ts";

export const desktopWorkspaceMode$ = computed((get) => {
  return get(workspaceModeEnabled$) && !get(mobileChatViewport$);
});

// The primary switches and the bottom tabs share their order. Workflows is
// reached through Settings or Me, outside the four keyboard shortcuts.
export const sidebarSections = [
  "chats",
  "devices",
  "connectors",
  "artifacts",
] as const;
export type SidebarSection = (typeof sidebarSections)[number];
export type WorkspaceSection = SidebarSection | "workflows";

export function sidebarSection(params: URLSearchParams): WorkspaceSection {
  const section = params.get("sb_type");
  if (section === "workflows") {
    return section;
  }
  return (
    sidebarSections.find((value) => {
      return value === section;
    }) ?? "chats"
  );
}

export function sectionParams(section: WorkspaceSection) {
  return section === "chats"
    ? new URLSearchParams()
    : new URLSearchParams({ sb_type: section });
}

export const workflowDirectoryKeys = {
  q: "sb_search",
  filter: "sb_filter",
  automation: "sb_automation",
  sort: "sb_sort",
} as const;
