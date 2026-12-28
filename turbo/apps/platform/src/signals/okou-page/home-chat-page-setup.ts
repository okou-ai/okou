import {
  markForkLanding$,
  takeForkLanding$,
} from "../chat-page/chat-thread-fork.ts";
import { setupAmbientClips$ } from "./website-motion-preview.ts";
import { claimDeveloperGuide$ } from "../onboarding/onboarding-computer.ts";
import { resetProjectUi$ } from "../projects/project-ui.ts";
import { discardRetiredTaskLink$ } from "../prompt-page/retired-task-link.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { HomeChatPage } from "../../views/okou-page/home-chat-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { searchParams$, updateSearchParams$ } from "../route.ts";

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
    const developer = set(claimDeveloperGuide$);
    set(
      setPwaComposeRequested$,
      developer || isPwaComposeRequested(get(searchParams$)),
    );
    set(setWorkspaceComposerContext$, { workspaceDraft });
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
    const prompt = params.get("prompt");
    if (!prompt) {
      await Promise.all([
        set(workspaceDraft.load$, signal),
        landing
          ? set(markForkLanding$, landing, workspaceDraft.draft, signal)
          : undefined,
      ]);
    }
    if (prompt) {
      const targetDraft = workspaceDraft.draft;
      set(targetDraft.clear$);
      set(targetDraft.setInput$, prompt);
      set(get(workspaceChatComposerSignals$).editor.focus$);
      const next = new URLSearchParams(params);
      next.delete("prompt");
      set(updateSearchParams$, next);
    }
  },
);
