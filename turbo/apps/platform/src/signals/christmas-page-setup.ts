import { christmasEnabled$ } from "./christmas-entry.ts";
import { detachedNavigateTo$ } from "./route.ts";
import { ROUTES } from "./route-paths.ts";
import { i18n } from "../i18n/index.ts";
import { createElement } from "react";
import { ChristmasPage } from "../views/okou-page/christmas-page.tsx";
import { updatePage$ } from "./react-router.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { updateDocumentTitle$ } from "./document-title.ts";
import { command } from "ccstate";
import { initializeChristmas$, watchChristmas$ } from "./christmas-page.ts";

export const setupChristmasPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const enabled = await get(christmasEnabled$);
    signal.throwIfAborted();
    if (!enabled) {
      set(detachedNavigateTo$, ROUTES.home, { replace: true });
      return;
    }
    set(initializeChristmas$);
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.christmas.title;
      }),
    );
    set(updatePage$, createElement(ChristmasPage), "none");
    await set(hideAppSkeleton$, signal);
    signal.throwIfAborted();
    set(watchChristmas$, signal);
  },
);
