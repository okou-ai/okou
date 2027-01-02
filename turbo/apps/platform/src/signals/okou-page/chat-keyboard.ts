import { command } from "ccstate";
import { workspaceChatComposerSignals$ } from "./workspace-composer-signals.ts";
import { rootRecordingEnabled$ } from "../external/feature-switch.ts";
import { shortcuts$ } from "./settings/user-preferences.ts";
import { setupGlobalShortcut } from "../../lib/setup-global-shortcut.ts";

export const setupChatKeyboardShortcuts$ = command(
  ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    setupGlobalShortcut(
      {
        voiceInput: {
          allowInEditableTarget: true,
          shouldHandle: () => {
            return !get(rootRecordingEnabled$);
          },
          run: () => {
            set(get(workspaceChatComposerSignals$).voice.toggle$);
          },
        },
      },
      signal,
      {
        shortcuts: () => {
          return get(shortcuts$);
        },
      },
    );
  },
);
