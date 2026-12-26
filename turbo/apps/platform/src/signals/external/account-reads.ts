import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { sessionTokenExpired } from "../api-client-base.ts";
import { authenticatedSessionKey$, clerkResourceVersion$ } from "../auth.ts";
import { createDemandReader } from "../utils.ts";

/**
 * Bind one demand queue to the app. A new session or explicit invalidation
 * drops the cached result, but only a reader starts the next request.
 */
export function createAccountRead<T>(
  load$: Command<Promise<T>, [AbortSignal]>,
) {
  const request$ = command(({ set }, _input: void, signal: AbortSignal) => {
    return set(load$, signal);
  });
  const open$ = createDemandReader(request$);
  const reader$ = state<ReturnType<typeof open$.write> | null>(null);
  const revision$ = state(0);
  const setup$ = command(({ set }, signal: AbortSignal) => {
    set(reader$, set(open$, signal));
  });
  const invalidate$ = command(({ set }) => {
    set(revision$, (value) => {
      return value + 1;
    });
  });
  const data$ = computed(async (get): Promise<T> => {
    get(authenticatedSessionKey$);
    get(revision$);
    const reader = get(reader$);
    if (!reader) {
      throw new Error("Account reads require application bootstrap");
    }
    return await reader.request();
  });
  return { setup$, invalidate$, data$ };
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
