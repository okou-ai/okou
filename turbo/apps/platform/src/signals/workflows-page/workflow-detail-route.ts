import { ROUTES } from "../route-paths.ts";

export const workflowDetailRoutes = {
  automations: ROUTES.workflowDetailAutomations,
  visualization: ROUTES.workflowDetailVisualization,
  instructions: ROUTES.workflowDetailInstructions,
  info: ROUTES.workflowDetailInfo,
} as const;

export type WorkflowDetailTab = keyof typeof workflowDetailRoutes;

export function workflowDetailTab(value: string | null): WorkflowDetailTab {
  if (value === "instructions" || value === workflowDetailRoutes.instructions) {
    return "instructions";
  }
  if (value === "info" || value === workflowDetailRoutes.info) {
    return "info";
  }
  if (
    value === "visualization" ||
    value === workflowDetailRoutes.visualization
  ) {
    return "visualization";
  }
  return "automations";
}

// Both native links and old bookmarks enter the same panel. Only forward
// selections owned by the detail view, never arbitrary query parameters.
export function workflowPanelParams(
  path: string,
  workflowId: string,
  search?: URLSearchParams,
) {
  const params = new URLSearchParams({
    pnl_type: "skill",
    pnl_workflowId: workflowId,
    pnl_tab: workflowDetailTab(path),
  });
  for (const key of ["file", "automationId", "workspaceId"]) {
    const value = search?.get(key);
    if (value) {
      params.set("pnl_" + key, value);
    }
  }
  return params;
}
