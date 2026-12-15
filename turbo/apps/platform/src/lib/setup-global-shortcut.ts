import { matchShortcut, isEditableTarget } from "@okouai/ui";
import { onDomEventFn } from "../signals/utils.ts";
import { captureKeyboardShortcut } from "./posthog.ts";

type GlobalShortcutCallback = (e: KeyboardEvent) => void | Promise<void>;

export interface GlobalShortcutBinding {
  readonly allowInEditableTarget?: boolean;
  readonly shouldHandle?: (e: KeyboardEvent) => boolean;
  readonly run: GlobalShortcutCallback;
}

export type GlobalShortcutBindings = Record<string, GlobalShortcutBinding>;

interface GlobalShortcutSetupOptions {
  readonly doc?: Document;
  readonly shouldHandleEvent?: (e: KeyboardEvent) => boolean;
}

function hasOpenDialog(doc: Document): boolean {
  return doc.querySelector('[role="dialog"]') !== null;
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
      // The embedded browser owns its keyboard, including shortcuts that
      // the host normally handles inside editable controls.
      e.composedPath().some((node) => {
        return (
          node instanceof HTMLElement &&
          node.dataset.browserSessionCdpViewer !== undefined
        );
      }) ||
      hasOpenDialog(doc) ||
      options.shouldHandleEvent?.(e) === false
    ) {
      return;
    }
    for (const [shortcut, binding] of Object.entries(bindings)) {
      if (matchShortcut(shortcut, e)) {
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
