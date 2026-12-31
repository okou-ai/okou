export type DesktopMenuCommand =
  | "closeTab"
  | "newChat"
  | "newProject"
  | "toggleChatList"
  | "searchWorkspace"
  | "showShortcuts";

export interface DesktopApplicationMenu {
  readonly subscribe: (
    run: (command: DesktopMenuCommand) => void,
    capabilities: { readonly newProject: boolean },
  ) => () => void;
  readonly setChatList: (state: "shown" | "hidden" | null) => void;
  readonly setCanCloseTab?: (enabled: boolean) => void;
}

export interface DesktopMenuChoice {
  readonly action: string;
  readonly deliver?: (data: string | Uint8Array) => Promise<boolean>;
}

export type DesktopMenu = (
  commands: readonly string[],
  file?: { readonly key: string; readonly name: string },
) => Promise<DesktopMenuChoice | undefined>;

function selectionRange(target: EventTarget | null) {
  const selection = window.getSelection();
  if (!selection?.rangeCount) {
    return null;
  }
  if (!selection.isCollapsed) {
    return selection.getRangeAt(0);
  }

  // Chromium reports a collapsed document range for selected lines in a
  // diff's shadow tree. Recover the actual bounds only for the clicked host.
  const root = target instanceof Element ? target.shadowRoot : null;
  if (!root || typeof selection.getComposedRanges !== "function") {
    return null;
  }
  const [passage] = selection.getComposedRanges({ shadowRoots: [root] });
  if (
    !passage ||
    passage.collapsed ||
    passage.startContainer.getRootNode() !== root
  ) {
    return null;
  }
  const range = document.createRange();
  range.setStart(passage.startContainer, passage.startOffset);
  range.setEnd(passage.endContainer, passage.endOffset);
  return range;
}

/** A selection may span several elements. Only the selected passage owns a click inside it. */
export function inSelection(event: MouseEvent): boolean {
  const range = selectionRange(event.target);
  if (!range) {
    return false;
  }
  return Array.from(range.getClientRects()).some((rect) => {
    return (
      event.clientX >= rect.left &&
      event.clientX <= rect.right &&
      event.clientY >= rect.top &&
      event.clientY <= rect.bottom
    );
  });
}
