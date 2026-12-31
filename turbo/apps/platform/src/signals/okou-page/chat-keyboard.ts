import { command } from "ccstate";
import { workspaceChatComposerSignals$ } from "./workspace-composer-signals.ts";
import { COMPOSER_VOICE_INPUT_SHORTCUT } from "../../lib/composer-voice-input-shortcut.ts";
import { setupGlobalShortcut } from "../../lib/setup-global-shortcut.ts";

export const setupChatKeyboardShortcuts$ = command(
  ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    setupGlobalShortcut(
      {
        [COMPOSER_VOICE_INPUT_SHORTCUT]: {
          allowInEditableTarget: true,
          run: () => {
            set(get(workspaceChatComposerSignals$).voice.toggle$);
          },
        },
      },
      signal,
    );
  },
);
