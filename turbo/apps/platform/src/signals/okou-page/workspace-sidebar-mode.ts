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
export type SidebarNavigationDirection = "prev" | "next";
export type WorkspaceSection = SidebarSection | "workflows";

export interface SidebarMove {
  readonly to: SidebarSection;
  readonly direction: "forward" | "backward";
}

/** Skills sits outside the switches, before the first of them. */
export function sidebarMove(
  from: WorkspaceSection,
  to: SidebarSection,
): SidebarMove {
  const order: readonly WorkspaceSection[] = sidebarSections;
  return {
    to,
    direction: order.indexOf(to) > order.indexOf(from) ? "forward" : "backward",
  };
}

export function sidebarSection(params: URLSearchParams): WorkspaceSection {
  const section = params.get("sb_type");
  if (section === "workflows" || section === "skills") {
    return "workflows";
  }
  return (
    sidebarSections.find((value) => {
      return value === section;
    }) ?? "chats"
  );
}

export function sectionParams(section: WorkspaceSection, asSkills = false) {
  return section === "chats"
    ? new URLSearchParams()
    : new URLSearchParams({
        sb_type: section === "workflows" && asSkills ? "skills" : section,
      });
}

export const workflowDirectoryKeys = {
  q: "sb_search",
  filter: "sb_filter",
  automation: "sb_automation",
  sort: "sb_sort",
} as const;
