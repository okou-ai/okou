import { setupAmbientClips$ } from "../okou-page/website-motion-preview.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { ChatThreadPage } from "../../views/okou-page/chat-thread-page.tsx";
import { updatePage$ } from "../react-router.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { hash$, syncRoutePanel$ } from "../route.ts";
import {
  setupLeftThread$,
  setupLeftThreadNotFound$,
} from "./chat-thread-panes.ts";
import { createThreadMetaLookup } from "./chat-thread-event-sourcing.ts";
import { recordBootstrapThreadMetadataTiming$ } from "../../lib/posthog.ts";
import { restoreNarrowPanelScroll$ } from "./chat-layout.ts";

const resolveLeftThreadMeta$ = createThreadMetaLookup();

function chatEventIdFromHash(hash: string): string | null {
  // Run admission gives the launch input the run ID, so both links use the
  // same event positioning path, including history outside the render window.
  const prefix = ["#event-", "#run-"].find((candidate) => {
    return hash.startsWith(candidate);
  });
  if (!prefix) {
    return null;
  }
  const encodedEventId = hash.slice(prefix.length);
  if (encodedEventId.length === 0) {
    return null;
  }
  return new URLSearchParams(
    `event=${encodedEventId.replaceAll("+", "%2B")}`,
  ).get("event");
}

const setupResolvedLeftThread$ = command(
  async (
    { set },
    threadId: string,
    initialEventId: string | null,
    signal: AbortSignal,
  ): Promise<void> => {
    const resolution = await set(resolveLeftThreadMeta$, threadId, signal);
    signal.throwIfAborted();
    set(recordBootstrapThreadMetadataTiming$, {
      cacheHydrationWaitMs: resolution.cacheHydrationWaitMs,
      cacheMissResolutionMs: resolution.cacheMissResolutionMs,
      resolutionPath: resolution.resolutionPath,
    });
    const { meta } = resolution;
    if (meta) {
      await set(setupLeftThread$, meta, initialEventId, signal);
      return;
    }
    await set(setupLeftThreadNotFound$, threadId, signal);
  },
);

const internalSetupChatPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const threadId = get(currentChatThreadId$);
    if (!threadId) {
      throw new Error("threadId is required to load chat page");
    }

    set(setupAmbientClips$, signal);
    set(updatePage$, createElement(ChatThreadPage), "chat");

    // A cached side chat can render while the primary transcript is offline.
    set(syncRoutePanel$);
    const initialEventId = chatEventIdFromHash(get(hash$));
    await set(setupResolvedLeftThread$, threadId, initialEventId, signal);
    signal.throwIfAborted();
    // Same-thread navigation retains the viewport but ends the old page's
    // closing await. The new page explicitly adopts its preserved reading.
    await set(restoreNarrowPanelScroll$, signal);
  },
);

export const setupChatPage$ = command(async ({ set }, signal: AbortSignal) => {
  await set(internalSetupChatPage$, signal);
  signal.throwIfAborted();
});
