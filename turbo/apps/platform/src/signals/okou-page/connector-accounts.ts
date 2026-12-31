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

import { inspectBuiltinAccounts } from "../builtin-account-setup.ts";
import { localConnectorAccounts$ } from "../connector-directory.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";
import { connectorChangeTarget } from "../connector-change.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import { savedBuiltinSlugs$, savedCustomIds$ } from "./connector-overview.ts";

const CONNECTOR_ACCOUNT_PAGE_SIZE = 50;
/** Keep account search responsive while coalescing normal typing bursts. */
const CONNECTOR_ACCOUNT_SEARCH_DEBOUNCE_MS = 250;
export const CONNECTOR_ACCOUNT_SEARCH_THRESHOLD = 6;

export { connectorAccountTargetKey };

/** Saved connector membership only; account facts are loaded for an open target. */
export const connectedConnectorTargetKeys$ = computed(async (get) => {
  const [customIds, saved] = await Promise.all([
    get(savedCustomIds$),
    get(savedBuiltinSlugs$),
  ]);
  return new Set([
    ...[...saved].map((slug) => {
      return `builtin:${slug}`;
    }),
    ...customIds.map((id) => {
      return `custom:${id}`;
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
function localAccountPage(
  accounts: readonly ConnectorAccountConnection[],
  search: string,
  limit: number,
): ConnectorAccountList {
  const term = search.toLowerCase();
  const matching = accounts.filter((account) => {
    return [
      account.id,
      account.displayName,
      account.externalEmail,
      account.externalUsername,
      account.externalId,
    ].some((value) => {
      return value?.toLowerCase().includes(term);
    });
  });
  return {
    available: true,
    connections: matching.slice(0, limit),
    nextCursor: matching.length > limit ? String(limit) : null,
    hasMultiplePages: limit > CONNECTOR_ACCOUNT_PAGE_SIZE,
    defaultConnection:
      accounts.find((account) => {
        return account.isDefault;
      }) ?? null,
  };
}
function checkedBuiltinAccounts(
  query$: State<ConnectorAccountQuery | null>,
  refreshVersion$?: Computed<number>,
) {
  const localTarget$ = computed((get) => {
    const target = get(query$)?.target;
    return target?.kind === "builtin" ? target : undefined;
  });
  return computed(async (get) => {
    const target = get(localTarget$);
    if (!target) {
      return undefined;
    }
    if (refreshVersion$) {
      get(refreshVersion$);
    }
    const local = await get(localConnectorAccounts$);
    if (!local) {
      return undefined;
    }
    const rows = local.filter((row) => {
      return row.connectorSlug === target.connectorSlug;
    });
    const checked = await inspectBuiltinAccounts(get(apiClient$), rows);
    if (!checked) {
      return undefined;
    }
    return [...checked.values()].sort((a, b) => {
      return b.createdAt.localeCompare(a.createdAt) || b.id.localeCompare(a.id);
    });
  });
}

function firstAccountPage(
  query$: State<ConnectorAccountQuery | null>,
  includeBuiltinScopeMismatch: boolean,
  refreshVersion$?: Computed<number>,
) {
  return computed(async (get): Promise<ConnectorAccountList> => {
    const query = get(query$);
    if (!query) {
      return emptyConnectorAccountPage();
    }
    if (refreshVersion$) {
      get(refreshVersion$);
    }
    return await fetchConnectorAccountPage({
      createClient: get(apiClient$),
      target: query.target,
      search: query.search,
      includeBuiltinScopeMismatch,
    });
  });
}

function accountPages(
  query$: State<ConnectorAccountQuery | null>,
  search$: State<string>,
  includeBuiltinScopeMismatch: boolean,
  refreshVersion$?: Computed<number>,
) {
  const lastPage$ = state<ConnectorAccountList | null>(null);
  const localLimit$ = state(CONNECTOR_ACCOUNT_PAGE_SIZE);
  const checkedAccounts$ = checkedBuiltinAccounts(query$, refreshVersion$);
  const firstPage$ = firstAccountPage(
    query$,
    includeBuiltinScopeMismatch,
    refreshVersion$,
  );
  const accounts$ = computed(async (get): Promise<ConnectorAccountList> => {
    const local = await get(checkedAccounts$);
    if (local) {
      return localAccountPage(
        local,
        get(query$)?.search ?? "",
        get(localLimit$),
      );
    }
    return get(lastPage$) ?? (await get(firstPage$));
  });
  const clearPages$ = command(({ set }) => {
    set(lastPage$, null);
    set(localLimit$, CONNECTOR_ACCOUNT_PAGE_SIZE);
  });
  const reload$ = command(({ get, set }, _signal: AbortSignal) => {
    const query = get(query$);
    if (query) {
      set(clearPages$);
      set(query$, { target: query.target, search: get(search$) });
    }
  });
  const loadMore$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const query = get(query$);
      if (!query) {
        return;
      }
      const local = await get(checkedAccounts$);
      signal.throwIfAborted();
      if (get(query$) !== query) {
        return;
      }
      if (local) {
        set(localLimit$, (limit) => {
          return limit + CONNECTOR_ACCOUNT_PAGE_SIZE;
        });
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
  return { accounts$, reload$, loadMore$, clearPages$ };
}

export function createConnectorAccountListSignals(
  options: {
    readonly includeBuiltinScopeMismatch?: true;
    readonly refreshVersion$?: Computed<number>;
  } = {},
) {
  const includeBuiltinScopeMismatch =
    options.includeBuiltinScopeMismatch === true;
  const query$ = state<ConnectorAccountQuery | null>(null);
  const search$ = state("");
  const resetTarget$ = resetSignal();
  const { accounts$, reload$, loadMore$, clearPages$ } = accountPages(
    query$,
    search$,
    includeBuiltinScopeMismatch,
    options.refreshVersion$,
  );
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
      set(clearPages$);
      set(query$, { target, search: "" });
      set(subscribe$, owner);
    },
  );
  const clearTarget$ = command(({ set }) => {
    set(resetTarget$);
    set(query$, null);
    set(search$, "");
    set(clearPages$);
  });
  const setSearch$ = createAccountSearch(query$, search$, reload$);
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
