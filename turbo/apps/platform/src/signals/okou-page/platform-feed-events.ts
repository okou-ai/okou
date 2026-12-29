import { command, computed, state, type State } from "ccstate";
import type { PlatformEvent } from "@okouai/api-contracts/contracts/feed";
import { feedContract } from "@okouai/api-contracts/client/feed";
import { workflowAutomationsContract } from "@okouai/api-contracts/client/workflows";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { reloadWorkflowData$ } from "../workflows-page/workflow-reload.ts";

export function createPlatformEventEntry(
  item: PlatformEvent,
  processedItemIds$: State<readonly string[]>,
) {
  const dismissed$ = computed((get) => {
    return get(processedItemIds$).includes(item.id);
  });
  const automationEnabled$ = state(false);
  const dismissal$ = state<Promise<void> | undefined>(undefined);
  const dismissEvent$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(dismissed$)) {
      return;
    }
    signal.throwIfAborted();
    await accept(
      get(apiClient$)(feedContract).dismiss({
        params: { id: item.id },
        fetchOptions: { signal },
      }),
      [204, 404],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (!get(dismissed$)) {
      set(processedItemIds$, (ids) => {
        return [...ids, item.id];
      });
    }
  });
  const dismiss$ = command(({ set }, signal: AbortSignal) => {
    const request = set(dismissEvent$, signal);
    set(dismissal$, request);
    return request;
  });
  const enable$ = command(
    async ({ get, set }, automationId: string, signal: AbortSignal) => {
      const client = get(apiClient$)(workflowAutomationsContract);
      const request = {
        params: { id: automationId },
        fetchOptions: { signal },
      };
      const options = { showErrorToast: false };
      const current = await accept(client.get(request), [200], signal, options);
      signal.throwIfAborted();
      // Recovery, another tab, or an earlier attempt may already have enabled it.
      if (!current.body.enabled) {
        await accept(client.enable(request), [200], signal, options);
      }
      signal.throwIfAborted();
      set(automationEnabled$, true);
      set(reloadWorkflowData$);
      await set(dismiss$, signal);
    },
  );
  return {
    item,
    dismissed$,
    automationEnabled$: computed((get) => {
      return get(automationEnabled$);
    }),
    dismissal$: computed((get) => {
      return get(dismissal$);
    }),
    dismiss$,
    enable$,
  };
}
