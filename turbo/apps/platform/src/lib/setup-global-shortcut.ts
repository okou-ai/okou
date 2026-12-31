import { isShortcutAction } from "@okouai/api-contracts/validators/keyboard-shortcuts";
import type { Shortcuts } from "./global-keyboard-shortcuts.ts";
import { matchShortcut, isEditableTarget } from "@okouai/ui";
import { onDomEventFn } from "../signals/utils.ts";
import { hasOpenDialog } from "./has-open-dialog.ts";
import { captureKeyboardShortcut } from "./posthog.ts";

type GlobalShortcutCallback = (e: KeyboardEvent) => void | Promise<void>;

export interface GlobalShortcutBinding {
  readonly allowInEditableTarget?: boolean;
  /** A shortcut owned by a dialog still yields to any other open dialog. */
  readonly allowedDialog?: string;
  readonly shouldHandle?: (e: KeyboardEvent) => boolean;
  readonly run: GlobalShortcutCallback;
}

export type GlobalShortcutBindings = Record<string, GlobalShortcutBinding>;

interface GlobalShortcutSetupOptions {
  readonly doc?: Document;
  readonly shortcuts?: () => Shortcuts;
}

/**
 * Attach keyboard shortcuts to `document` with automatic cleanup via AbortSignal.
 *
 * Callbacks are wrapped with `onDomEventFn` so they can be async (fire-and-forget
 * with proper abort-error handling). Text-entry targets are ignored by default;
 * individual bindings can opt in with `allowInEditableTarget`. Once matched, a
 * shortcut owns the keydown so the focused control cannot handle it again.
 */
export function setupGlobalShortcut(
  bindings: GlobalShortcutBindings,
  signal: AbortSignal,
  options: GlobalShortcutSetupOptions = {},
): () => void {
  const doc = options.doc ?? document;
  const onKeyDown = onDomEventFn((e: KeyboardEvent) => {
    if (
      e.defaultPrevented ||
      e.isComposing ||
      e.keyCode === 229 ||
      // The embedded browser owns its keyboard, including shortcuts that
      // the host normally handles inside editable controls.
      e.composedPath().some((node) => {
        return (
          node instanceof HTMLElement &&
          node.dataset.browserSessionCdpViewer !== undefined
        );
      })
    ) {
      return;
    }
    for (const [key, binding] of Object.entries(bindings)) {
      const shortcut = isShortcutAction(key)
        ? options.shortcuts?.()[key].binding
        : key;
      if (shortcut && matchShortcut(shortcut, e)) {
        if (hasOpenDialog(doc, binding.allowedDialog)) {
          return;
        }
        if (binding.shouldHandle?.(e) === false) {
          continue;
        }
        if (isEditableTarget(e.target) && !binding.allowInEditableTarget) {
          return;
        }
        e.preventDefault();
        e.stopPropagation();
        if (!e.repeat) {
          captureKeyboardShortcut(shortcut);
        }
        return binding.run(e);
      }
    }
  });
  doc.addEventListener("keydown", onKeyDown, { capture: true, signal });
  return () => {
    doc.removeEventListener("keydown", onKeyDown, true);
  };
}
