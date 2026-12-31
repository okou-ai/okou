import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { setupAgentCatalog$ } from "../agent-catalog.ts";
import { takeForkLanding$ } from "../chat-page/chat-thread-fork.ts";
import { setupAmbientClips$ } from "./website-motion-preview.ts";
import { claimDeveloperGuide$ } from "../onboarding/onboarding-computer.ts";
import { resetProjectUi$ } from "../projects/project-ui.ts";
import { discardRetiredTaskLink$ } from "../prompt-page/retired-task-link.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { HomeChatPage } from "../../views/okou-page/home-chat-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { openLinkedCustomConnector$ } from "./settings/custom-connectors.ts";
import {
  sidebarSection$,
  searchParams$,
  replaceSearchParams$,
  updateSearchParams$,
} from "../route.ts";

import { setTalkDraft$ } from "./chat-draft.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import {
  resetChatPageModelSelection$,
  startChatGreetingVisit$,
} from "./chat-page.ts";
import { ensureDraft$, type WorkspaceDraftEntry } from "./workspace-draft.ts";
import {
  workspaceChatComposerSignals$,
  setWorkspaceComposerContext$,
} from "./workspace-composer-signals.ts";
import { checkUnifiedSettingsParam$ } from "./settings/settings-dialog.ts";
import { setupChatKeyboardShortcuts$ } from "./chat-keyboard.ts";
import {
  isPwaComposeRequested,
  setPwaComposeRequested$,
} from "./pwa-navigation.ts";
import { i18n } from "../../i18n/index.ts";
import { setAgentPhoneConnectDialogOpen$ } from "./agentphone.ts";

export const setupHomeChatPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(discardRetiredTaskLink$);
    const landing = set(takeForkLanding$, null, signal);
    const workspaceDraft: WorkspaceDraftEntry = await set(ensureDraft$, signal);
    set(setupAmbientClips$, signal);
    set(resetProjectUi$);
    const developer =
      get(sidebarSection$) === "chats" && set(claimDeveloperGuide$);
    set(
      setPwaComposeRequested$,
      developer || isPwaComposeRequested(get(searchParams$)),
    );
    set(setWorkspaceComposerContext$, { workspaceDraft }, landing);
    set(setupAgentCatalog$, signal);
    set(get(workspaceChatComposerSignals$).setup$, signal);
    set(setTalkDraft$, workspaceDraft.draft);
    set(startChatGreetingVisit$);
    set(resetChatPageModelSelection$);
    set(setAgentPhoneConnectDialogOpen$, false);
    set(updatePage$, createElement(HomeChatPage), "chat");

    await set(hideAppSkeleton$, signal);

    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.chat.documentTitle;
      }),
    );
    set(setupChatKeyboardShortcuts$, signal);
    await set(checkUnifiedSettingsParam$, signal);

    const params = get(searchParams$);
    if (
      get(sidebarSection$) === "connectors" &&
      params.has("editCustomConnector")
    ) {
      await set(openLinkedCustomConnector$, signal);
      signal.throwIfAborted();
    }
    const prompt = params.get("prompt");
    if (prompt) {
      const targetDraft = workspaceDraft.draft;
      set(targetDraft.clear$);
      set(targetDraft.setInput$, prompt);
      set(get(workspaceChatComposerSignals$).editor.focus$);
    }
    const unified = get(workspaceModeEnabled$);
    // Directory switches are in-place edits. Keep a prepared composer on
    // its own URL even after consuming its prompt or developer guide.
    if (prompt || (developer && unified)) {
      const next = new URLSearchParams(params);
      next.delete("prompt");
      if (unified) {
        next.set("compose", "1");
        set(replaceSearchParams$, next);
      } else {
        set(updateSearchParams$, next);
      }
    }
    if (!prompt) {
      await set(workspaceDraft.load$, signal);
    }
  },
);
