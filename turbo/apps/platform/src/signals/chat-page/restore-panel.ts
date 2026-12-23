import { command } from "ccstate";
import { activeRoute$ } from "../active-route.ts";

import { searchParams$, pathParams$ } from "../route.ts";
import { syncVisibleGitFolders$ } from "../projects/project-git.ts";
import { syncGitDetail$ } from "../projects/project-git-review.ts";
import { createThreadMetaLookup } from "./chat-thread-event-sourcing.ts";
import {
  currentLeftThread$,
  clearPanelThread$,
  startPanelThread$,
  setupRightThread$,
  setupRightThreadNotFound$,
} from "./chat-thread-panes.ts";

import { restoreThreadTool$ } from "./restore-thread-tool.ts";

const resolveRightThreadMeta$ = createThreadMetaLookup();

// Direct entry and history restore the same panel. Only a side chat (or
// a tool owned by that chat) requires a second thread lifetime.
export const restorePanel$ = command(
  async ({ get, set }, initial: boolean, parent: AbortSignal) => {
    const params = get(searchParams$);

    set(syncGitDetail$);
    set(syncVisibleGitFolders$);
    if (get(activeRoute$) !== "chat") {
      await set(restoreThreadTool$, null, parent);
      return;
    }
    const main = get(pathParams$)?.threadId;
    const panel = params.get("panel");
    const id =
      panel === "mail"
        ? params.get("mailThread")
        : panel && panel !== "git"
          ? params.get("threadId")
          : null;
    const left = get(currentLeftThread$);
    if (!initial && left) {
      set(left.panel.dismiss$);
    }
    if (!id || id === main) {
      set(clearPanelThread$);
      if (!initial && left) {
        set(left.mail.prepareLocation$, parent);
        await set(restoreThreadTool$, left, parent);
      }
      return;
    }
    const signal = set(startPanelThread$, parent);
    const { meta } = await set(resolveRightThreadMeta$, id, signal);
    signal.throwIfAborted();
    if (meta) {
      await set(setupRightThread$, meta, signal);
    } else {
      await set(setupRightThreadNotFound$, id, signal);
    }
  },
);

export const restorePanelHistory$ = command(
  async ({ set }, signal: AbortSignal) => {
    await set(restorePanel$, false, signal);
  },
);
