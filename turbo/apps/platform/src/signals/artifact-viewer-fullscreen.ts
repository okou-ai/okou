import { command, computed, state, type Computed } from "ccstate";
import { animationFrame } from "signal-timers";
import { onRef } from "./utils.ts";

function isOverlayTarget(target: EventTarget | null) {
  return (
    target instanceof Element &&
    !!target.closest('[role="dialog"], [role="menu"], [role="listbox"]')
  );
}

const focusExitButtonRef$ = onRef(
  command((_context, element: HTMLElement, _signal: AbortSignal) => {
    element.focus({ preventScroll: true });
  }),
);

export function createArtifactViewerFullscreenSignals(
  overlayOpen$: Computed<boolean>,
) {
  const expanded$ = state(false);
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
    set(expanded$, false);
    animationFrame(
      () => {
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
        "keydown",
        (event) => {
          if (
            event.key === "Escape" &&
            !event.defaultPrevented &&
            !get(overlayOpen$) &&
            get(expanded$) &&
            !document.fullscreenElement &&
            !isOverlayTarget(event.target)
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
        set(expanded$, false);
      });
    }),
  );

  const enter$ = command(({ set }) => {
    set(expanded$, true);
  });

  return {
    containerRef$,
    container$: computed((get) => {
      return get(internalContainer$);
    }),
    enterButtonRef$,
    enter$,
    exit$: close$,
    exitButtonRef$: focusExitButtonRef$,
    fullscreen$: computed((get) => {
      return get(expanded$);
    }),
  };
}
