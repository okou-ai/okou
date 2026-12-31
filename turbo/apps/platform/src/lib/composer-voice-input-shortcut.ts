import { fixedShortcuts } from "@okouai/api-contracts/validators/keyboard-shortcuts";
import { ariaShortcut } from "./global-keyboard-shortcuts.ts";

export const COMPOSER_VOICE_INPUT_SHORTCUT = fixedShortcuts.voiceInput;

export const COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS = ariaShortcut(
  COMPOSER_VOICE_INPUT_SHORTCUT,
);
