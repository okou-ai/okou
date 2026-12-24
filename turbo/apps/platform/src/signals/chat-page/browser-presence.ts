import { command, computed, state } from "ccstate";
import { browserContract } from "@okouai/api-contracts/client/browser";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { textToMessageDocument } from "../okou-page/user-message-document-codec.ts";
import { sendChatEvent } from "./chat-event-api.ts";

export type BrowserPresenceSignals = ReturnType<
  typeof createBrowserPresenceSignals
>;

export function createBrowserPresenceSignals(threadId: string) {
  const confirmed$ = state(false);
  const pending$ = state<{ takeOver: boolean; sending: Promise<void> } | null>(
    null,
  );
  const memberInControl$ = computed((get) => {
    return get(pending$)?.takeOver ?? get(confirmed$);
  });

  const send$ = command(
    async ({ get, set }, takeOver: boolean, signal: AbortSignal) => {
      const previous = get(pending$);
      if (previous) {
        await previous.sending;
      }
      signal.throwIfAborted();
      const client = get(apiClient$);
      if (takeOver) {
        await accept(
          client(browserContract).takeOver({
            params: { threadId },
            body: {},
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
      } else {
        const prompt = i18n.t(($) => {
          return $.browserSession.presence.handBackMessage;
        });
        const userMessage = textToMessageDocument(prompt);
        if (!userMessage) {
          throw new Error("Failed to serialize the browser handback message");
        }
        await sendChatEvent(
          client,
          {
            threadId,
            clientEventId: crypto.randomUUID(),
            chatThreadSortEventId: crypto.randomUUID(),
            prompt,
            hasTextContent: true,
            userMessage,
          },
          signal,
        );
      }
      signal.throwIfAborted();
      set(confirmed$, takeOver);
    },
  );

  // Only transitions send a message. CDP input never waits for the server.
  const setControl$ = command(
    async ({ get, set }, takeOver: boolean, signal: AbortSignal) => {
      if (get(memberInControl$) === takeOver) {
        return;
      }
      const sending = set(send$, takeOver, signal);
      set(pending$, { takeOver, sending });
      await sending.finally(() => {
        // On failure, expose the last successful action so the user can retry.
        if (get(pending$)?.sending === sending) {
          set(pending$, null);
        }
      });
    },
  );

  const pageInput$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(memberInControl$)) {
      return;
    }
    const enabled = (await get(featureSwitches$))[
      FeatureSwitchKey.CloudBrowserPanel
    ];
    signal.throwIfAborted();
    if (enabled) {
      await set(setControl$, true, signal);
    }
  });

  return { memberInControl$, setControl$, pageInput$ };
}
