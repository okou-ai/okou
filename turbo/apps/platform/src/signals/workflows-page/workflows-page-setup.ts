import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { WorkflowDirectoryPage } from "../../views/workflows-page/workflow-directory-page.tsx";
import { clerk$ } from "../auth.ts";
import { workflowAsSkills$ } from "../external/feature-switch.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { reloadWorkflows$ } from "./workflows-signals.ts";

export const setupWorkflowsPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    let introduceSkills = false;
    if (get(workflowAsSkills$)) {
      const clerk = await get(clerk$);
      signal.throwIfAborted();
      if (clerk.organization && clerk.user) {
        const seen = localStorageSignals(
          "skills-introduction:" + clerk.organization.id + ":" + clerk.user.id,
        );
        introduceSkills = !get(seen.get$);
        if (introduceSkills) {
          set(seen.set$, "1");
        }
      }
    }
    set(
      updatePage$,
      createElement(WorkflowDirectoryPage, { introduceSkills }),
      "sidebar",
    );
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.workflows.common.workflows;
      }),
    );
    set(reloadWorkflows$);
    await set(hideAppSkeleton$, signal);
  },
);
