import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { connectorAccountTargetKey } from "@okouai/api-contracts/validators/connector-accounts";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type {
  ConnectorAccountConnection,
  ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";

import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";
import { connectorChangeTarget } from "../connector-change.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import {
  savedBuiltinSlugs$,
  userConnectedConnectors$,
} from "./connector-overview.ts";

const CONNECTOR_ACCOUNT_PAGE_SIZE = 50;
/** Keep account search responsive while coalescing normal typing bursts. */
const CONNECTOR_ACCOUNT_SEARCH_DEBOUNCE_MS = 250;
export const CONNECTOR_ACCOUNT_SEARCH_THRESHOLD = 6;

export { connectorAccountTargetKey };

/** Only include saved targets that have a card in the connector directory. */
export const connectedConnectorTargetKeys$ = computed(async (get) => {
  const [connected, saved] = await Promise.all([
    get(userConnectedConnectors$),
    get(savedBuiltinSlugs$),
  ]);
  return new Set([
    ...[...saved].map((slug) => {
      return `builtin:${slug}`;
    }),
    ...connected.customConnectors.flatMap((connector) => {
      return connector.integrationManaged ? [] : [`custom:${connector.id}`];
    }),
  ]);
});

export const connectedConnectorsBadge$ = computed(async (get) => {
  const connected = await get(connectedConnectorTargetKeys$);
  return { count: connected.size };
});

function emptyConnectorAccountPage(): ConnectorAccountList {
  return {
    connections: [],
    nextCursor: null,
    available: false,
    defaultConnection: null,
  };
}

export interface ConnectorAccountList {
  readonly connections: readonly ConnectorAccountConnection[];
  readonly nextCursor: string | null;
  readonly available: boolean;
  readonly defaultConnection: ConnectorAccountConnection | null;
  readonly hasMultiplePages?: boolean;
}

function targetListQuery(
  target: ConnectorAccountTarget,
  search: string,
  cursor?: string,
  includeBuiltinScopeMismatch = false,
) {
  const page = {
    limit: CONNECTOR_ACCOUNT_PAGE_SIZE,
    ...(search ? { search } : {}),
    ...(cursor ? { cursor } : {}),
  };
  return target.kind === "builtin"
    ? {
        ...page,
        kind: target.kind,
        connectorSlug: target.connectorSlug,
        ...(includeBuiltinScopeMismatch
          ? { includeScopeMismatch: "true" as const }
          : {}),
      }
    : {
        ...page,
        kind: target.kind,
        customConnectorId: target.customConnectorId,
      };
}

interface ConnectorAccountPageRequest {
  readonly createClient: ApiClientFactory;
  readonly target: ConnectorAccountTarget;
  readonly search: string;
  readonly cursor?: string;
  readonly includeBuiltinScopeMismatch: boolean;
}

async function fetchConnectorAccountPage(
  args: ConnectorAccountPageRequest,
  signal?: AbortSignal,
): Promise<ConnectorAccountList> {
  const enriched =
    args.includeBuiltinScopeMismatch && args.target.kind === "builtin";
  const result = await accept(
    args.createClient(connectorAccountsContract).connections({
      query: targetListQuery(args.target, args.search, args.cursor, enriched),
      fetchOptions: { signal },
    }),
    [200, 404],
  );
  if (result.status === 404) {
    return emptyConnectorAccountPage();
  }
  return { ...result.body, available: true };
}

interface ConnectorAccountQuery {
  readonly target: ConnectorAccountTarget;
  readonly search: string;
}
function createConnectorAccountQuerySubscription(
  query$: State<ConnectorAccountQuery | null>,
  reload$: Command<void, [AbortSignal]>,
) {
  const invalidateFromRealtime$ = command(
    ({ get, set }, payload: unknown, signal: AbortSignal) => {
      const target = get(query$)?.target;
      const changed = connectorChangeTarget(payload);
      if (
        target &&
        changed &&
        connectorAccountTargetKey(target) === connectorAccountTargetKey(changed)
      ) {
        set(reload$, signal);
      }
      return false;
    },
  );
  return command(({ get, set }, signal: AbortSignal) => {
    if (get(query$)) {
      set(
        setAblyPayloadLoop$,
        {
          scope: "member",
          topic: "connector:changed",
          loopCommand$: invalidateFromRealtime$,
        },
        signal,
      );
    }
  });
}

function createAccountSearch(
  query$: State<ConnectorAccountQuery | null>,
  search$: State<string>,
  reload$: Command<void, [AbortSignal]>,
) {
  const applySearch$ = debounceCommand(
    command(
      ({ get, set }, query: ConnectorAccountQuery, signal: AbortSignal) => {
        if (get(query$) === query && get(search$) !== query.search) {
          set(reload$, signal);
        }
      },
    ),
    CONNECTOR_ACCOUNT_SEARCH_DEBOUNCE_MS,
  );
  return command(async ({ get, set }, value: string, signal: AbortSignal) => {
    const search = value.trimStart();
    if (search === get(search$)) {
      return;
    }
    set(search$, search);
    const query = get(query$);
    if (!query) {
      return;
    }
    if (search) {
      await set(applySearch$, query, signal);
    } else {
      set(reload$, signal);
    }
  });
}
export function createConnectorAccountListSignals(
  options: {
    readonly includeBuiltinScopeMismatch?: true;
    readonly refreshVersion$?: Computed<number>;
  } = {},
) {
  const includeBuiltinScopeMismatch =
    options.includeBuiltinScopeMismatch === true;
  const lastPage$ = state<ConnectorAccountList | null>(null);
  const query$ = state<ConnectorAccountQuery | null>(null);
  const search$ = state("");
  const resetTarget$ = resetSignal();
  const reload$ = command(({ get, set }, _signal: AbortSignal) => {
    const query = get(query$);
    if (query) {
      set(lastPage$, null);
      set(query$, { target: query.target, search: get(search$) });
    }
  });
  const subscribe$ = createConnectorAccountQuerySubscription(query$, reload$);
  const setTarget$ = command(
    ({ get, set }, target: ConnectorAccountTarget, signal: AbortSignal) => {
      const current = get(query$);
      if (
        current &&
        connectorAccountTargetKey(current.target) ===
          connectorAccountTargetKey(target)
      ) {
        return;
      }
      const owner = set(resetTarget$, signal);
      set(search$, "");
      set(lastPage$, null);
      set(query$, { target, search: "" });
      set(subscribe$, owner);
    },
  );
  const clearTarget$ = command(({ set }) => {
    set(resetTarget$);
    set(query$, null);
    set(search$, "");
    set(lastPage$, null);
  });
  const setSearch$ = createAccountSearch(query$, search$, reload$);
  const firstPage$ = computed(async (get): Promise<ConnectorAccountList> => {
    const query = get(query$);
    if (!query) {
      return emptyConnectorAccountPage();
    }
    if (options.refreshVersion$) {
      get(options.refreshVersion$);
    }
    return await fetchConnectorAccountPage({
      createClient: get(apiClient$),
      target: query.target,
      search: query.search,
      includeBuiltinScopeMismatch,
    });
  });
  const accounts$ = computed(async (get): Promise<ConnectorAccountList> => {
    return get(lastPage$) ?? (await get(firstPage$));
  });
  const loadMore$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const query = get(query$);
      if (!query) {
        return;
      }
      const previous = get(lastPage$);
      const previousPage = previous ?? (await get(firstPage$));
      signal.throwIfAborted();
      if (get(query$) !== query) {
        return;
      }
      const cursor = previousPage.nextCursor;
      if (!cursor) {
        return;
      }
      const page = await fetchConnectorAccountPage(
        {
          createClient: get(apiClient$),
          target: query.target,
          search: query.search,
          cursor,
          includeBuiltinScopeMismatch,
        },
        signal,
      );
      signal.throwIfAborted();
      if (get(query$) !== query || get(lastPage$) !== previous) {
        return;
      }
      if (page.available) {
        set(lastPage$, {
          ...previousPage,
          connections: [...previousPage.connections, ...page.connections],
          nextCursor: page.nextCursor,
          hasMultiplePages: true,
        });
      } else {
        set(reload$, signal);
        await get(accounts$);
        signal.throwIfAborted();
      }
    },
  );
  return {
    search$: computed((get) => {
      return get(search$);
    }),
    accounts$,
    setTarget$,
    clearTarget$,
    setSearch$,
    reload$,
    loadMore$,
  };
}
