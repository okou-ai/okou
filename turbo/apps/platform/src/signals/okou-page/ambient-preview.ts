import { PRESENTATION_EMBED_ASSET_BASE } from "@okouai/core/official-template-preview-urls";
import { command, computed, state, type Command } from "ccstate";
import { onDomEventFn, onRef } from "../utils.ts";

const playerOrigin = new URL(PRESENTATION_EMBED_ASSET_BASE).origin;

export type AmbientAction =
  "pause" | "background" | "previous" | "next" | "first" | "last";

export interface AmbientState {
  readonly background: boolean;
  readonly page: number;
}

function isAmbientState(value: unknown): value is AmbientState {
  return (
    typeof value === "object" &&
    value !== null &&
    "type" in value &&
    value.type === "ambient-state" &&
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
          // Only this deck on the dedicated asset origin can drive the dialog.
          if (
            event.origin !== playerOrigin ||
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
    get(player$)?.frame.contentWindow?.postMessage(
      { type: "ambient-control", action },
      playerOrigin,
    );
  });
  return { bind$, status$, control$ };
}
