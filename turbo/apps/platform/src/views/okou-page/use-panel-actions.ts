import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { Command } from "ccstate";
import { useGet, useSet } from "ccstate-react";
import { detach, Reason } from "../../signals/utils.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";

// The panel can survive navigation, and closing it aborts its own view.
// Check the initiating view before dispatch, then let the page own the reveal.
export function useClosePanel(close$: Command<void, [AbortSignal]>) {
  const close = useSet(close$);
  const view = useViewSignal();
  const page = useGet(pageSignal$);
  return () => {
    if (!view.aborted && !page.aborted) {
      close(page);
    }
  };
}

export function useTogglePanelFullscreen<Args extends unknown[]>(
  toggle$: Command<Promise<void>, [...Args, AbortSignal]>,
  ...args: Args
) {
  const toggle = useSet(toggle$);
  const view = useViewSignal();
  const page = useGet(pageSignal$);
  return () => {
    detach(toggle(...args, AbortSignal.any([view, page])), Reason.DomCallback);
  };
}
