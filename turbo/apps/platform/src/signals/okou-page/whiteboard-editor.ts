import { command, computed, state } from "ccstate";
import { loadWhiteboardEditor } from "../../lib/whiteboard-runtime.ts";
import { onRef } from "../utils.ts";

const editorRevision$ = state(0);

export const whiteboardEditor$ = computed((get) => {
  get(editorRevision$);
  return loadWhiteboardEditor();
});

export const retryWhiteboardEditor$ = command(({ set }) => {
  set(editorRevision$, (revision) => {
    return revision + 1;
  });
});

export const whiteboardPanelRef$ = onRef<HTMLElement>(
  command((_context, element: HTMLElement) => {
    element.focus();
  }),
);
