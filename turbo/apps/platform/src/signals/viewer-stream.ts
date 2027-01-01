import { command, computed, state, type Command } from "ccstate";
import { pageRouter, panelRouter } from "./route.ts";
import { detach, onRef, Reason, resetSignal } from "./utils.ts";

export interface Viewer {
  element: HTMLDivElement;
  deviceId: string;
  passive: boolean;
  stop(): void;
}

// The stream can start before React commits, and a layout change can replace
// the host without replacing the stream. Both paths use the same surface.
export function createViewerStream(
  connect$: Command<Promise<void>, [Viewer, AbortSignal]>,
  sidebar: boolean,
) {
  const surface$ = state<{ element: HTMLDivElement; id?: string } | null>(null);
  const reset$ = resetSignal();
  const element$ = command(({ get, set }) => {
    const current = get(surface$);
    if (current) {
      return current.element;
    }
    const element = document.createElement("div");
    set(surface$, { element });
    return element;
  });
  const run$ = command(
    async (
      { set },
      element: HTMLDivElement,
      deviceId: string,
      passive: boolean,
      signal: AbortSignal,
    ) => {
      function stop() {
        if (!signal.aborted) {
          set(reset$);
        }
      }
      await set(connect$, { element, deviceId, passive, stop }, signal).finally(
        stop,
      );
    },
  );
  const open$ = command(
    ({ set }, id: string, parent: AbortSignal, passive?: boolean) => {
      parent.throwIfAborted();
      const signal = set(reset$, parent);
      const element = set(element$);
      set(surface$, { element, id });
      detach(set(run$, element, id, !!passive, signal), Reason.Daemon);
    },
  );
  return {
    mount$: onRef(
      command(({ set }, host: HTMLDivElement, signal: AbortSignal) => {
        const element = set(element$);
        host.append(element);
        signal.addEventListener(
          "abort",
          () => {
            element.remove();
          },
          { once: true },
        );
      }),
    ),
    opened$: computed((get) => {
      return !!get(surface$)?.id;
    }),
    open$,
    retry$: command(({ get, set }) => {
      const id = get(surface$)?.id;
      const owner = set(
        sidebar ? panelRouter.readSignal$ : pageRouter.readSignal$,
      );
      if (id && owner) {
        set(open$, id, owner);
      }
    }),
    recover$: command(({ get, set }) => {
      const id = get(surface$)?.id;
      const owner = set(
        sidebar ? panelRouter.readSignal$ : pageRouter.readSignal$,
      );
      if (id && owner) {
        set(open$, id, owner, true);
      }
    }),
    close$: command(({ get, set }) => {
      const surface = get(surface$);
      if (surface?.id) {
        set(surface$, { element: surface.element });
        set(reset$);
      }
    }),
  };
}
