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

export function usePanelLayoutAction(
  action$: Command<Promise<void>, [AbortSignal]>,
) {
  const action = useSet(action$);
  const view = useViewSignal();
  const page = useGet(pageSignal$);
  return () => {
    detach(action(AbortSignal.any([view, page])), Reason.DomCallback);
  };
}
