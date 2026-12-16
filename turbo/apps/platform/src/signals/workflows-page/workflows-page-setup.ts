import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { WorkflowDirectoryPage } from "../../views/workflows-page/workflow-directory-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { reloadWorkflows$ } from "./workflows-signals.ts";

export const setupWorkflowsPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(updatePage$, createElement(WorkflowDirectoryPage), "sidebar");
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
