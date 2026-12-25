import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { rootSignal$, rootVersion$ } from "../root-signal.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { sessionTokenExpired } from "../api-client-base.ts";
import { clerkResourceVersion$ } from "../auth.ts";
import { createDemandReader } from "../utils.ts";

/**
 * Prepare a shared read at bootstrap or invalidation. Only its first reader
 * wakes the command, so pages that don't use this data pay no network cost.
 * The command keeps the app lifetime even when the first page unmounts.
 */
export function createAccountRead<T>(
  load$: Command<Promise<T>, [AbortSignal]>,
) {
  const request$ = command(({ set }, _input: void, signal: AbortSignal) => {
    return set(load$, signal);
  });
  const open$ = createDemandReader(request$);
  const revision$ = state<{
    root: number;
    reader: ReturnType<typeof open$.write>;
  } | null>(null);
  const prepare$ = command(({ get, set }) => {
    const signal = get(rootSignal$);
    const root = get(rootVersion$);
    const current = get(revision$);
    // Keep one demand queue for the app lifetime. Invalidation drops the
    // computed result without starting another read or stranding a waiter.
    const reader = current?.root === root ? current.reader : set(open$, signal);
    set(revision$, { root, reader });
  });
  const data$ = computed(async (get): Promise<T> => {
    const revision = get(revision$);
    if (!revision) {
      throw new Error("Account reads require application bootstrap");
    }
    return await revision.reader.request();
  });
  return { prepare$, data$ };
}

// An expired response alone opts into the next Clerk resource update. Ordinary
// profile refreshes must not evict successful reads or reset composer choices.
export function createSessionRead<
  T extends { status: number; headers: Headers; body: unknown },
>(
  load: (client: ApiClientFactory, signal: AbortSignal) => Promise<T>,
  revision$: Computed<number> | State<number>,
) {
  const open$ = createDemandReader(load);
  const reader$ = state<ReturnType<typeof open$.write> | null>(null);
  const setup$ = command(({ set }, signal: AbortSignal) => {
    set(reader$, set(open$, signal));
  });
  const data$ = computed(
    async (get): Promise<Extract<T, { status: 200 }>["body"]> => {
      get(revision$);
      const reader = get(reader$);
      if (!reader) {
        throw new Error("Session reads require application bootstrap");
      }
      const request = reader.request(get(apiClient$));
      const result = await accept(request, [200], undefined, {
        onUnauthorized(response) {
          if (sessionTokenExpired(response)) {
            get(clerkResourceVersion$);
          }
        },
      });
      return result.body;
    },
  );
  return { setup$, data$ };
}
