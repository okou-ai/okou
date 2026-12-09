import { command, computed, state, type Command } from "ccstate";
import { delay } from "signal-timers";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { onRef } from "../utils.ts";
import type { ComposerConnectorSignals } from "./connectors.ts";

export const noQuickActionData$ = computed(() => {
  return Promise.resolve(null);
});

export const revealQuickActionTool$ = onRef<HTMLElement>(
  command((_context, element: HTMLElement, _signal: AbortSignal) => {
    element.scrollIntoView?.({ block: "nearest", inline: "nearest" });
  }),
);

export function createComposerQuickActions(
  connector: ComposerConnectorSignals,
  insertText$: Command<void, [string]>,
) {
  const selected$ = state<ConnectorSlug | null>(null);
  const selectTool$ = command(({ set }, slug: ConnectorSlug | null) => {
    set(selected$, slug);
  });
  const feedback$ = state<{
    readonly id: string;
    readonly version: number;
  } | null>(null);
  const clearFeedbackRef$ = onRef(
    command(
      async ({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
        const previous = get(feedback$);
        const clear = () => {
          if (get(feedback$) === previous) {
            set(feedback$, null);
          }
        };
        signal.addEventListener("abort", clear, { once: true });
        await delay(1400, { signal });
        signal.removeEventListener("abort", clear);
        clear();
      },
    ),
  );
  const pending$ = state<{
    readonly prompt: string;
    readonly feedbackId: string | undefined;
    readonly missing: readonly PlatformConnectorCatalogStatusItem[];
  } | null>(null);
  const cancel$ = command(({ set }) => {
    set(pending$, null);
  });
  const openConnect$ = command(
    ({ set }, item: PlatformConnectorCatalogStatusItem) => {
      set(connector.updateConnectorUiState$, {
        showAddDialog: false,
        selectedConnectorSlug: item.slug,
        selectedConnector: item,
      });
    },
  );
  const prepare$ = command(
    (
      { get, set },
      prompt: string,
      missing: readonly PlatformConnectorCatalogStatusItem[],
      feedbackId?: string,
    ) => {
      const first = missing[0];
      if (first) {
        set(pending$, { prompt, feedbackId, missing });
        set(openConnect$, first);
        return;
      }
      set(cancel$);
      set(insertText$, prompt);
      if (feedbackId !== undefined) {
        set(feedback$, {
          id: feedbackId,
          version: (get(feedback$)?.version ?? 0) + 1,
        });
      }
    },
  );
  const connect$ = command(
    ({ set }, item: PlatformConnectorCatalogStatusItem) => {
      set(cancel$);
      set(openConnect$, item);
    },
  );
  const connected$ = command(({ get, set }, slug: ConnectorSlug) => {
    const pending = get(pending$);
    if (pending?.missing[0]?.slug === slug) {
      set(
        prepare$,
        pending.prompt,
        pending.missing.slice(1),
        pending.feedbackId,
      );
    }
  });

  return {
    selected$,
    selectTool$,
    feedback$,
    clearFeedbackRef$,
    cancel$,
    connect$,
    prepare$,
    connected$,
  };
}
