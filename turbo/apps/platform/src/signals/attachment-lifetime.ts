import { command } from "ccstate";
import { pageSignal$ } from "./page-signal.ts";

// Resources and a reopened attachment can reuse a result on the same page.
// A pinned preview can also keep using it after the main chat changes.
export const onAttachmentReleased$ = command(
  ({ get }, release: () => void, view: AbortSignal) => {
    const page = get(pageSignal$);
    const leave = () => {
      if (view.aborted) {
        release();
      } else {
        view.addEventListener("abort", release, { once: true });
      }
    };
    if (page.aborted) {
      leave();
    } else {
      page.addEventListener("abort", leave, { once: true });
    }
  },
);
