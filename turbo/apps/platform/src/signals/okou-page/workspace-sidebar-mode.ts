import { computed } from "ccstate";
import { workspaceSidebarEnabled$ } from "../external/feature-switch.ts";
import { mobileChatViewport$ } from "./pwa-navigation.ts";

export const workspaceSidebar$ = computed((get) => {
  return get(workspaceSidebarEnabled$) && !get(mobileChatViewport$);
});

export const sidebarSections = [
  "chats",
  "devices",
  "connectors",
  "artifacts",
] as const;
export type SidebarSection = (typeof sidebarSections)[number];

export function sidebarSection(params: URLSearchParams): SidebarSection {
  const section = params.get("sb_type");
  return (
    sidebarSections.find((value) => {
      return value === section;
    }) ?? "chats"
  );
}
