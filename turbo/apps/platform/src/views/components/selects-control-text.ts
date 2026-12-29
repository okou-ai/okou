import type { MouseEvent, PointerEvent } from "react";

function controlSelection(control: HTMLElement) {
  const selection = control.ownerDocument.getSelection();
  return selection &&
    !selection.isCollapsed &&
    selection.rangeCount > 0 &&
    control.contains(selection.getRangeAt(0).commonAncestorContainer)
    ? selection
    : null;
}

/** A new press on a control's icon can leave its old text selection intact.
 * Preserve it for context clicks and Shift-click extension. */
export function startControlSelection(event: PointerEvent<HTMLElement>) {
  if (event.button === 0 && !event.ctrlKey && !event.shiftKey) {
    controlSelection(event.currentTarget)?.removeAllRanges();
  }
}

/** A pointer click can end a drag across a control's text. Keyboard activation
 * always runs the action, even when a selection is still visible. */
export function selectsControlText(event: MouseEvent<HTMLElement>) {
  return event.detail !== 0 && controlSelection(event.currentTarget) !== null;
}

/** Labels and disclosure summaries activate through the browser's default click action. */
export function preventActivationOnSelection(event: MouseEvent<HTMLElement>) {
  if (selectsControlText(event)) {
    event.preventDefault();
  }
}
