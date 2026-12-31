import { managedByDesktop } from "../../lib/desktop-chat.ts";
import { command, computed } from "ccstate";
import { delay } from "signal-timers";
import { workflowAutomationsContract } from "@okouai/api-contracts/client/workflows";
import { IN_VITEST } from "../../env.ts";
import { accept } from "../../lib/accept.ts";
import { automationEventDestination } from "../../lib/automation-event-location.ts";
import { apiClient$ } from "../api-client.ts";
import { clerk$, currentOrgInfo$ } from "../auth.ts";
import { pathname$, searchParams$, panelSearchParams$ } from "../route.ts";
import { onRef } from "../utils.ts";
import { workflowReloadVersion$ } from "./workflow-reload.ts";
import {
  currentWorkflowDetail$,
  workflowPanelId$,
} from "./workflows-signals.ts";

export const revealAutomationEventLoadingRef$ = onRef(
  command(async (_context, element: HTMLElement, signal: AbortSignal) => {
    element.hidden = true;
    await delay(IN_VITEST ? 0 : 200, { signal });
    signal.throwIfAborted();
    element.hidden = false;
  }),
);

export const automationEventTarget$ = computed((get) => {
  return automationEventDestination(
    get(pathname$),
    (get(workflowPanelId$)
      ? get(panelSearchParams$)
      : get(searchParams$)
    ).toString(),
  );
});

export const workflowAutomationEventAccess$ = computed(async (get) => {
  get(workflowReloadVersion$);
  const target = get(automationEventTarget$);
  if (!target) {
    return { status: "unavailable" } as const;
  }
  const org = await get(currentOrgInfo$);
  if (org?.id !== target.workspaceId) {
    const clerk = await get(clerk$);
    const user = clerk.user;
    if (!user) {
      return { status: "unavailable" } as const;
    }
    // Recheck live membership rather than treating the event snapshot as
    // an access grant. Membership pagination is finite, not timed polling.
    let page = 1;
    let seen = 0;
    let hasMore = true;
    while (hasMore) {
      const memberships = await user.getOrganizationMemberships({
        initialPage: page,
        pageSize: 100,
      });
      const membership = memberships.data.find((item) => {
        return item.organization.id === target.workspaceId;
      });
      if (membership) {
        return {
          status: "switchWorkspace",
          workspaceName: membership.organization.name,
        } as const;
      }
      seen += memberships.data.length;
      hasMore = memberships.data.length > 0 && seen < memberships.total_count;
      page += 1;
    }
    return { status: "unavailable" } as const;
  }
  // The personal event is a historical snapshot, not proof the target
  // still exists or belongs to this user/workspace.
  const response = await accept(
    get(apiClient$)(workflowAutomationsContract).get({
      params: { id: target.automationId },
    }),
    [200, 403, 404],
    undefined,
    { showErrorToast: false },
  );
  if (response.status === 403) {
    return { status: "unavailable" } as const;
  }
  const detail = await get(currentWorkflowDetail$);
  if (response.status === 404) {
    // A retired installation can outlive its automation. An authorized workflow
    // snapshot is the only content available on this historical event link.
    return detail?.id === target.workflowId &&
      detail.official?.definitionLifecycle === "retired"
      ? ({ status: "ready" } as const)
      : ({ status: "unavailable" } as const);
  }
  if (
    !detail ||
    !detail.automations.some((automation) => {
      return automation.id === target.automationId;
    })
  ) {
    return { status: "unavailable" } as const;
  }
  return { status: "ready" } as const;
});

export const switchAutomationEventWorkspace$ = command(
  async ({ get }, signal: AbortSignal) => {
    const access = await get(workflowAutomationEventAccess$);
    signal.throwIfAborted();
    const target = get(automationEventTarget$);
    if (access.status !== "switchWorkspace" || !target) {
      return;
    }
    if (managedByDesktop()) {
      return;
    }
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    // The normal org-switch watcher reloads the controlled URL in the new
    // workspace. It does not carry arbitrary return URLs or business actions.
    await clerk.setActive({ organization: target.workspaceId });
    signal.throwIfAborted();
  },
);
