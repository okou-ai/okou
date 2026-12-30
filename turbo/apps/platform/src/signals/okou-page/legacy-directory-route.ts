import { uuid } from "zod";
import { ROUTES } from "../route-paths.ts";
import {
  sectionParams,
  workflowDirectoryKeys,
} from "./workspace-sidebar-mode.ts";

// Only the four directory roots are aliases. Standalone viewers still need
// their own setup, including native confirmation on Mac.
function directorySection(path: string, params: URLSearchParams) {
  if (path === ROUTES.workflows) {
    return "workflows";
  }
  if (path === ROUTES.artifacts) {
    return "artifacts";
  }
  if (
    path !== ROUTES.computers &&
    path !== ROUTES.connectors &&
    path !== "/devices"
  ) {
    return null;
  }
  if (
    ["terminal", "localAgent", "desktop"].some((key) => {
      return uuid().safeParse(params.get(key)).success;
    })
  ) {
    return null;
  }
  return path === ROUTES.connectors && params.get("scope") !== "remote-control"
    ? "connectors"
    : "devices";
}

const directoryKeys = {
  connectors: { keywords: "sb_search", category: "sb_category" },
  devices: {
    keywords: "sb_search",
    remoteDevice: "remoteDevice",
    remoteResource: "remoteResource",
    connectionSearch: "connectionSearch",
    computerUseGuide: "computerUseGuide",
  },
  artifacts: {
    q: "sb_search",
    category: "sb_category",
    direction: "sb_direction",
    tab: "sb_tab",
  },
  workflows: workflowDirectoryKeys,
} as const;

export function legacyDirectoryParams(path: string, params: URLSearchParams) {
  // The router also matches directory bookmarks with a trailing slash.
  const section = directorySection(path.replace(/\/$/, ""), params);
  if (!section) {
    return null;
  }
  // Do not carry another section's sb_* values or turn a stray prompt into
  // a prepared chat when resolving a bookmark.
  const next = sectionParams(section);
  const keys: Readonly<Record<string, string>> = directoryKeys[section];
  for (const [key, value] of params) {
    if (key.startsWith("pnl_") || key === "settings") {
      next.append(key, value);
    } else if (Object.hasOwn(keys, key)) {
      next.set(keys[key], value);
    }
  }
  if (section === "artifacts" && params.get("collection") === "favorites") {
    next.set("sb_filter", "favorites");
  }
  if (section === "connectors") {
    const scope = params.get("scope");
    const edit = params.get("editCustomConnector");
    const permissions = params.get("connectorPermissions");
    if (scope === "connected" || scope === "custom") {
      next.set("sb_filter", scope);
    }
    if (scope === "custom" && edit) {
      next.set("editCustomConnector", edit);
    }
    if (permissions) {
      next.set("pnl_type", "connector");
      next.set("pnl_connectorSlug", permissions);
      next.set("pnl_connectorPermissions", "1");
    }
  }
  return next;
}
