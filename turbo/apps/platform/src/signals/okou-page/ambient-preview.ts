import { command, computed, state, type Command } from "ccstate";
import { onDomEventFn, onRef } from "../utils.ts";

export type AmbientAction =
  "pause" | "background" | "previous" | "next" | "first" | "last";

interface AmbientState {
  readonly paused: boolean;
  readonly background: boolean;
  readonly page: number;
}

function isAmbientState(value: unknown): value is AmbientState {
  return (
    typeof value === "object" &&
    value !== null &&
    "type" in value &&
    value.type === "ambient-state" &&
    "paused" in value &&
    typeof value.paused === "boolean" &&
    "background" in value &&
    typeof value.background === "boolean" &&
    "page" in value &&
    typeof value.page === "number" &&
    Number.isSafeInteger(value.page) &&
    value.page >= 0
  );
}

export function createAmbientPreview(close$: Command<void, []>) {
  const player$ = state<{
    frame: HTMLIFrameElement;
    status: AmbientState;
  } | null>(null);
  const status$ = computed((get) => {
    return get(player$)?.status;
  });
  const clear$ = command(({ set }) => {
    set(player$, null);
  });
  const bind$ = onRef(
    command(({ set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      window.addEventListener(
        "message",
        onDomEventFn((event: MessageEvent<unknown>) => {
          // A sandbox without allow-same-origin has an opaque origin. Bind the
          // controls to this particular window, never to other sandbox frames.
          if (
            event.origin !== "null" ||
            !frame.contentWindow ||
            event.source !== frame.contentWindow
          ) {
            return;
          }
          if (event.data === "ambient-close") {
            set(close$);
          } else if (isAmbientState(event.data)) {
            set(player$, { frame, status: event.data });
          }
        }),
        { signal },
      );
      signal.addEventListener(
        "abort",
        () => {
          set(clear$);
        },
        { once: true },
      );
    }),
  );
  const control$ = command(({ get }, action: AmbientAction) => {
    // Only non-sensitive commands can target the opaque sandbox.
    get(player$)?.frame.contentWindow?.postMessage(
      { type: "ambient-control", action },
      "*",
    );
  });
  return { bind$, status$, control$ };
}
