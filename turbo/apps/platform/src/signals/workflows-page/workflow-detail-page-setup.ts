import { command } from "ccstate";
import { toast } from "@okouai/ui/components/ui/sonner";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { reloadWorkflowData$ } from "./workflow-reload.ts";
import { createElement } from "react";
import {
  isMorningBriefDefinitionName,
  MORNING_BRIEF_PREFERENCES_FOCUS,
  MORNING_BRIEF_PREFERENCES_ROUTE,
  MORNING_BRIEF_PREFERENCES_SECTION,
} from "@okouai/api-contracts/validators/morning-brief-preference";

import { i18n } from "../../i18n/index.ts";
import {
  WorkflowDetailPage,
  WorkflowAutomationEventPage,
} from "../../views/workflows-page/workflow-detail-page.tsx";
import { automationEventTarget$ } from "./workflow-automation-event.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import {
  currentWorkflowDetail$,
  resetWorkflowDetailUiState$,
  workflowPanelId$,
} from "./workflows-signals.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$, navigatePanel$ } from "../route.ts";
import { cancelGoogleCalendarRecovery$ } from "./google-calendar-recovery.ts";

export const setupWorkflowDetail$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const panel = get(workflowPanelId$);
    set(cancelGoogleCalendarRecovery$);
    signal.addEventListener(
      "abort",
      () => {
        set(cancelGoogleCalendarRecovery$);
        set(resetWorkflowDetailUiState$);
      },
      { once: true },
    );
    set(resetWorkflowDetailUiState$);
    set(
      setAblyInvalidationLoop$,
      {
        scope: "member",
        topic: "connector:changed",
        invalidations: [reloadWorkflowData$],
      },
      signal,
    );
    if (get(automationEventTarget$)) {
      // Event links recheck live access, including after an org switch.
      // The destination page also permits read-only inspection of an exact
      // system-managed automation without exposing Workflow editing.
      set(reloadWorkflowData$);
      if (panel) {
        return;
      }
      set(updatePage$, createElement(WorkflowAutomationEventPage), "sidebar");
      set(
        updateDocumentTitle$,
        i18n.t(($) => {
          return $.feedEvents.automationDisabled.viewAutomation;
        }),
      );
      await set(hideAppSkeleton$, signal);
      return;
    }
    const detail = await get(currentWorkflowDetail$);
    signal.throwIfAborted();
    if (!detail) {
      if (panel) {
        return;
      }
      toast.error(
        i18n.t(($) => {
          return $.workflows.detail.notFound;
        }),
      );
      set(detachedNavigateTo$, ROUTES.workflows, { replace: true });
      return;
    }
    // A direct link to a retained snapshot opens its read-only files. Old settings
    // shortcuts without snapshot content keep their original destination.
    const hasArchivedContent =
      detail.official?.definitionLifecycle === "retired" &&
      (!isMorningBriefDefinitionName(detail.official.definitionName) ||
        Boolean(detail.instruction) ||
        Boolean(detail.files?.length));
    if (detail.official && !hasArchivedContent) {
      if (isMorningBriefDefinitionName(detail.official.definitionName)) {
        const searchParams = new URLSearchParams({
          settings: MORNING_BRIEF_PREFERENCES_SECTION,
          focus: MORNING_BRIEF_PREFERENCES_FOCUS,
        });
        set(detachedNavigateTo$, MORNING_BRIEF_PREFERENCES_ROUTE, {
          searchParams,
          replace: true,
        });
      } else if (panel) {
        set(navigatePanel$, new URLSearchParams());
      } else {
        set(detachedNavigateTo$, ROUTES.workflows, { replace: true });
      }
      return;
    }
    if (panel) {
      return;
    }
    set(updatePage$, createElement(WorkflowDetailPage), "sidebar");
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.workflows.common.workflow;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
