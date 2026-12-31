import {
  isNamedShortcutAction,
  shortcutBinding,
  type GlobalShortcutAction,
  type NamedShortcutAction,
  type NumberedShortcut,
  type Shortcuts,
} from "./global-keyboard-shortcuts.ts";
import { matchShortcut, isEditableTarget } from "@okouai/ui";
import { onDomEventFn } from "../signals/utils.ts";
import { hasOpenDialog } from "./has-open-dialog.ts";
import { captureKeyboardShortcut } from "./posthog.ts";

type GlobalShortcutCallback = (e: KeyboardEvent) => void | Promise<void>;

interface GlobalShortcutBinding {
  readonly allowInEditableTarget?: boolean;
  /** A shortcut owned by a dialog still yields to any other open dialog. */
  readonly allowedDialog?: string;
  readonly shouldHandle?: (e: KeyboardEvent) => boolean;
  readonly run: GlobalShortcutCallback;
}

export interface NumberedShortcutBinding extends GlobalShortcutBinding {
  readonly action: NumberedShortcut;
}

export type GlobalShortcutBindings = Partial<
  Record<NamedShortcutAction, GlobalShortcutBinding>
> & {
  readonly numbered?: readonly NumberedShortcutBinding[];
};

interface GlobalShortcutSetupOptions {
  readonly doc?: Document;
  readonly shortcuts: () => Shortcuts;
}

/**
 * Attach keyboard shortcuts to `document` with automatic cleanup via AbortSignal.
 *
 * Callbacks are wrapped with `onDomEventFn` so they can be async (fire-and-forget
 * with proper abort-error handling). Text-entry targets are ignored by default;
 * individual bindings can opt in with `allowInEditableTarget`. Once matched, a
 * shortcut owns the keydown so the focused control cannot handle it again.
 */
export function setupGlobalShortcut<T extends GlobalShortcutBindings>(
  // Reject extra keys even when bindings come from a variable or a spread.
  bindings: T & Record<Exclude<keyof T, keyof GlobalShortcutBindings>, never>,
  signal: AbortSignal,
  options: GlobalShortcutSetupOptions,
): () => void {
  const doc = options.doc ?? document;
  const { numbered = [], ...named }: GlobalShortcutBindings = bindings;
  const entries: (GlobalShortcutBinding & { action: GlobalShortcutAction })[] =
    [...numbered];
  for (const [action, binding] of Object.entries(named)) {
    if (!isNamedShortcutAction(action)) {
      throw new Error(`Unknown global shortcut action: ${action}`);
    }
    entries.push({ ...binding, action });
  }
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
    const shortcuts = options.shortcuts();
    for (const binding of entries) {
      const shortcut = shortcutBinding(binding.action, shortcuts);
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
