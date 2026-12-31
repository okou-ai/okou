import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { PwaMePage } from "../../views/okou-page/pwa-me-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { initializePwaMePage$ } from "./pwa-me-page.ts";

export const setupPwaMePage$ = command(async ({ set }, signal: AbortSignal) => {
  set(updatePage$, createElement(PwaMePage), "sidebar");
  set(
    updateDocumentTitle$,
    i18n.t(($) => {
      return $.appShell.pwaNavigation.me;
    }),
  );
  await set(hideAppSkeleton$, signal);
  await set(initializePwaMePage$, signal);
});
