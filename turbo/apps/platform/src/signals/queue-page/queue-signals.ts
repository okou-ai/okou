import { onRef, setLoop } from "../utils.ts";
import { command, computed, state } from "ccstate";
import { runsQueueContract } from "@okouai/api-contracts/client/run-routes";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";

const queueDataReload$ = state(0);

/** Async computed — auto-fetches queue data when subscribed. */
export const queueData$ = computed(async (get) => {
  get(queueDataReload$);
  const client = get(apiClient$)(runsQueueContract);
  const result = await accept(client.getQueue(), [200]);
  return result.body;
});

export const reloadQueueData$ = command(({ set }) => {
  set(queueDataReload$, (value) => {
    return value + 1;
  });
});

export const computersData$ = computed(async (get) => {
  get(queueDataReload$);
  const client = get(apiClient$)(runsQueueContract);
  const result = await accept(
    client.getQueue({ query: { computers: "1" } }),
    [200],
  );
  return result.body;
});
export const monitorComputers$ = onRef(
  command(({ set }, _host: HTMLElement, signal: AbortSignal) => {
    let initial = true;
    setLoop(
      () => {
        if (!initial && !document.hidden) {
          set(reloadQueueData$);
        }
        initial = false;
        return false;
      },
      15_000,
      signal,
      { testIntervalMs: 15_000 },
    );
  }),
);
