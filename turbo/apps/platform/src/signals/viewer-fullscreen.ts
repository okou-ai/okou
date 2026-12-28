import { command, computed, state, type Command, type Computed } from "ccstate";
import { animationFrame } from "signal-timers";
import { onRef, settle, waitForAnimationFrame } from "./utils.ts";

type FullscreenMode = "windowed" | "native" | "immersive";

const focusExitButtonRef$ = onRef(
  command((_context, element: HTMLElement, _signal: AbortSignal) => {
    element.focus({ preventScroll: true });
  }),
);

export function createViewerFullscreenSignals(
  overlayOpen$: Computed<boolean>,
  resizePanel$?: Command<void, []>,
) {
  const internalMode$ = state<FullscreenMode>("windowed");
  const internalContainer$ = state<HTMLElement | null>(null);
  const internalTrigger$ = state<HTMLElement | null>(null);

  const enterButtonRef$ = onRef(
    command(({ set }, element: HTMLElement, signal: AbortSignal) => {
      set(internalTrigger$, element);
      signal.addEventListener("abort", () => {
        set(internalTrigger$, null);
      });
    }),
  );

  const close$ = command(({ get, set }, signal: AbortSignal) => {
    const immersive = get(internalMode$) === "immersive";
    set(internalMode$, "windowed");
    animationFrame(
      () => {
        if (immersive && resizePanel$) {
          set(resizePanel$);
        }
        if (!get(overlayOpen$)) {
          get(internalTrigger$)?.focus({ preventScroll: true });
        }
      },
      { signal },
    );
  });

  const containerRef$ = onRef(
    command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      set(internalContainer$, element);
      const ownerDocument = element.ownerDocument;
      ownerDocument.addEventListener(
        "fullscreenchange",
        () => {
          if (ownerDocument.fullscreenElement === element) {
            set(internalMode$, "native");
          } else if (
            get(internalMode$) === "native" &&
            !element.contains(ownerDocument.fullscreenElement)
          ) {
            set(close$, signal);
          }
        },
        { signal },
      );
      ownerDocument.addEventListener(
        "keydown",
        (event) => {
          if (
            event.key === "Escape" &&
            !event.isComposing &&
            !event.defaultPrevented &&
            !get(overlayOpen$) &&
            get(internalMode$) === "immersive"
          ) {
            event.preventDefault();
            set(close$, signal);
          }
        },
        { signal },
      );
      signal.addEventListener("abort", () => {
        set(internalContainer$, null);
        set(internalTrigger$, null);
        set(internalMode$, "windowed");
      });
    }),
  );

  const enter$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const container = get(internalContainer$);
    if (!container) {
      return;
    }
    if (
      container.ownerDocument.fullscreenEnabled &&
      typeof container.requestFullscreen === "function"
    ) {
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const result = await settle(container.requestFullscreen(), signal);
      if (get(internalContainer$) !== container) {
        return;
      }
      if (result.ok) {
        if (container.ownerDocument.fullscreenElement === container) {
          set(internalMode$, "native");
        }
        return;
      }
    }
    // A missing or denied API still allows expansion within the page.
    set(internalMode$, "immersive");
    if (resizePanel$) {
      await waitForAnimationFrame(signal);
      signal.throwIfAborted();
      set(resizePanel$);
    }
  });

  const exit$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const container = get(internalContainer$);
    if (container && container.ownerDocument.fullscreenElement === container) {
      await container.ownerDocument.exitFullscreen();
      signal.throwIfAborted();
    }
    set(close$, signal);
  });

  return {
    containerRef$,
    container$: computed((get) => {
      return get(internalContainer$);
    }),
    mode$: computed((get) => {
      return get(internalMode$);
    }),
    enterButtonRef$,
    enter$,
    exit$,
    exitButtonRef$: focusExitButtonRef$,
    fullscreen$: computed((get) => {
      return get(internalMode$) !== "windowed";
    }),
  };
}
