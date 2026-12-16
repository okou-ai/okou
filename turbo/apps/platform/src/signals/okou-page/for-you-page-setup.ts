import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { ForYouPage } from "../../views/okou-page/for-you-page.tsx";

import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { resetProjectUi$ } from "../projects/project-ui.ts";
import { updatePage$ } from "../react-router.ts";
import { setupForYouPageKeyboardShortcuts$ } from "./chat-keyboard.ts";
import { setupForYouCards$, snapshotForYouSummary$ } from "./for-you.ts";

export const setupForYouPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(setupForYouCards$, signal);
    set(setupForYouPageKeyboardShortcuts$, signal);
    set(resetProjectUi$);
    await set(snapshotForYouSummary$, signal);
    signal.throwIfAborted();
    set(updatePage$, createElement(ForYouPage), "chat");
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.chat.agentSuggestions.forYou.title;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
