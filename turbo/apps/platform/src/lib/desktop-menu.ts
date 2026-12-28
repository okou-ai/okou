export interface DesktopMenuChoice {
  readonly action: string;
  readonly deliver?: (
    data: string | Uint8Array | { text: string; html: string },
  ) => Promise<boolean>;
}

export type DesktopMenu = (
  commands: readonly string[],
  file?: { readonly key: string; readonly name: string },
) => Promise<DesktopMenuChoice | undefined>;

/** A selection may span several elements. Only the selected passage owns a click inside it. */
export function inSelection(event: MouseEvent): boolean {
  const selection = window.getSelection();
  if (!selection || selection.isCollapsed || !selection.rangeCount) {
    return false;
  }
  const range = selection.getRangeAt(0);
  return Array.from(range.getClientRects()).some((rect) => {
    return (
      event.clientX >= rect.left &&
      event.clientX <= rect.right &&
      event.clientY >= rect.top &&
      event.clientY <= rect.bottom
    );
  });
}
