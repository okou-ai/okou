import { command } from "ccstate";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import {
  activateMainTab$,
  canUseMainTabs$,
  mainTabs$,
  openMainTab$,
  type MainPage,
} from "../chat-page/main-tabs.ts";
import { panelCollapsed$ } from "../chat-page/panel-location.ts";
import { activatePanelTab$, panelTabs$ } from "../chat-page/panel-tabs.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import { detachedNavigateTo$, sideChatId } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import {
  focusComposerElement,
  focusRootVoiceComposer$,
  rootVoiceActive$,
  rootVoiceFocusedComposer$,
  rootVoiceLastVisitedTarget$,
  rootVoiceMountedComposers$,
  setPendingRootVoiceFocusTarget$,
  startRootVoiceRecording$,
  type LastVisitedVoiceTarget,
  type RootVoiceComposerHandle,
} from "./root-voice-recording.ts";

function findMountedComposer(
  mounted: ReadonlyMap<string, RootVoiceComposerHandle>,
  draftTarget: string,
  panelCollapsed: boolean,
): RootVoiceComposerHandle | undefined {
  for (const handle of mounted.values()) {
    if (handle.draftTarget !== draftTarget) {
      continue;
    }
    if (
      panelCollapsed &&
      handle.element.closest('[data-sidebar-layout-owner="panel"]') !== null
    ) {
      continue;
    }
    return handle;
  }
  return undefined;
}

function pageMatchesTarget(
  page: MainPage,
  target: LastVisitedVoiceTarget,
): boolean {
  if (target.threadId) {
    return page.type === "chat" && page.threadId === target.threadId;
  }
  return page.type === "home";
}

/**
 * Return focus to the last visited thread/composer without auto-sending.
 * Checks open main tabs and panel tabs first; opens a new tab if absent.
 */
export const returnToLastVoiceComposer$ = command(
  async ({ get, set }, rootSignal: AbortSignal): Promise<void> => {
    rootSignal.throwIfAborted();
    const fallbackThreadId = get(currentChatThreadId$) ?? undefined;
    const target: LastVisitedVoiceTarget = get(rootVoiceLastVisitedTarget$) ?? {
      draftTarget: fallbackThreadId ? `thread:${fallbackThreadId}` : "new-chat",
      threadId: fallbackThreadId,
    };

    const mounted = findMountedComposer(
      get(rootVoiceMountedComposers$),
      target.draftTarget,
      get(panelCollapsed$),
    );
    if (mounted) {
      set(focusRootVoiceComposer$, mounted);
      focusComposerElement(mounted.element);
      return;
    }

    if (get(canUseMainTabs$)) {
      const mainSelection = await get(mainTabs$);
      rootSignal.throwIfAborted();
      const matchingMainTab = mainSelection?.tabs.find((tab) => {
        return pageMatchesTarget(tab.page, target);
      });
      if (matchingMainTab) {
        set(setPendingRootVoiceFocusTarget$, target.draftTarget);
        set(activateMainTab$, matchingMainTab);
        return;
      }
    }

    if (target.threadId) {
      const panelSelection = await get(panelTabs$);
      rootSignal.throwIfAborted();
      const matchingPanelTab = panelSelection.tabs.find((tab) => {
        return sideChatId(new URLSearchParams(tab.query)) === target.threadId;
      });
      if (matchingPanelTab) {
        set(setPendingRootVoiceFocusTarget$, target.draftTarget);
        set(activatePanelTab$, matchingPanelTab);
        return;
      }
    }

    set(setPendingRootVoiceFocusTarget$, target.draftTarget);
    const page: MainPage = target.threadId
      ? { type: "chat", threadId: target.threadId }
      : { type: "home" };
    if (get(canUseMainTabs$)) {
      set(openMainTab$, page);
      return;
    }
    if (target.threadId) {
      set(detachedNavigateTo$, ROUTES.chat, {
        pathParams: { threadId: target.threadId },
      });
      return;
    }
    set(detachedNavigateTo$, ROUTES.home);
  },
);

export const toggleRootVoiceShortcut$ = command(
  async ({ get, set }, rootSignal: AbortSignal): Promise<void> => {
    rootSignal.throwIfAborted();
    if (!get(rootRecordingEnabled$)) {
      return;
    }
    const focused = get(rootVoiceFocusedComposer$);
    if (focused) {
      focused.element
        .querySelector<HTMLButtonElement>("[data-composer-voice-toggle]")
        ?.click();
      return;
    }
    if (get(rootVoiceActive$)) {
      await set(returnToLastVoiceComposer$, rootSignal);
      return;
    }
    await set(startRootVoiceRecording$, rootSignal);
  },
);
