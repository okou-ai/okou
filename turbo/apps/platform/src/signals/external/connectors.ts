import { inspectBuiltinAccounts } from "../builtin-account-setup.ts";
import { localConnectorAccounts$ } from "../connector-directory.ts";
import { command, computed, state, type Computed, type State } from "ccstate";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import type {
  PublicConnectorCatalogDiscoveryResponse,
  PublicConnectorCatalogConnectItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import { builtinConnectorAccountFacts } from "@okouai/api-contracts/validators/connector-accounts";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  reloadUserConnectedConnectors$,
  savedBuiltinSlugs$,
} from "../okou-page/connector-overview.ts";
import { builtinConnectorAccountProjectionVersion$ } from "../okou-page/connector-account-projection.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { apiClient$ } from "../api-client";
import { debounceCommand, detach, Reason, resetSignal } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
import { featureSwitches$ } from "./feature-switch.ts";
import type {
  PlatformConnectorCatalogStatusItem,
  PlatformConnectorConnectionStatus,
} from "../connector-domain.ts";

/** Catalog visibility and usable default-account completion are separate facts. */
export function withConnectorCompletion<
  T extends PublicConnectorCatalogConnectItem,
>(item: T) {
  return withMemberAccount(item, null);
}

/**
 * Reload trigger for connector signals.
 * Increment to force recomputation of connectors$.
 */
const internalReloadBuiltinConnectors$ = state(0);

function memberAccountConnectionStatus(
  account: ConnectorAccountConnection | null | undefined,
  scopeMismatch: boolean | undefined,
): PlatformConnectorConnectionStatus | undefined {
  if (!account) {
    return "not-connected";
  }
  if (account.connectionStatus === "reconnect-required") {
    return "reconnect-required";
  }
  if (scopeMismatch === undefined) {
    return undefined;
  }
  return scopeMismatch ? "scope-mismatch" : "connected";
}

function accountScopeDiff(connectorSlug: ConnectorSlug, connectionId: string) {
  return computed(async (get) => {
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).scopeDiff({
        params: { connectionId },
        query: { connectorSlug },
      }),
      [200],
    );
    return result.body;
  });
}

/** Project a known canonical default for UI; unknown setup never claims readiness. */
export function withMemberAccount<T extends PublicConnectorCatalogConnectItem>(
  item: T,
  account: ConnectorAccountConnection | null | undefined,
) {
  const facts = account
    ? builtinConnectorAccountFacts(item, account)
    : undefined;
  const connectionStatus = memberAccountConnectionStatus(
    account,
    facts?.scopeMismatch,
  );
  return {
    ...item,
    connected:
      account?.connectionStatus === "connected" &&
      connectionStatus === "connected" &&
      (account.tokenExpiresAt === null || facts?.supportsRefresh !== undefined),
    connectionStatus,
    scopeMismatch: account ? facts?.scopeMismatch : false,
    authMethodSupportsRefresh: account ? facts?.supportsRefresh : false,
    tokenExpiresAt: account?.tokenExpiresAt ?? null,
    connection: account ?? null,
    scopeDiff$: account?.scopeMismatch
      ? accountScopeDiff(item.slug, account.id)
      : undefined,
  };
}

/** Visible connect lists read defaults only for their saved member targets. */
export function withBuiltinConnectorDefaults<
  T extends PublicConnectorCatalogConnectItem,
>(items$: Computed<Promise<readonly T[]>>) {
  return computed(async (get) => {
    get(builtinConnectorsReloadVersion$);
    const accounts = get(apiClient$)(connectorAccountsContract);
    const [items, saved, local] = await Promise.all([
      get(items$),
      get(savedBuiltinSlugs$),
      get(localConnectorAccounts$),
    ]);
    if (local) {
      const visible = new Set(
        items.map((item) => {
          return item.slug;
        }),
      );
      const defaults = local.filter((row) => {
        return row.isDefault && visible.has(row.connectorSlug);
      });
      const checked = await inspectBuiltinAccounts(get(apiClient$), defaults);
      if (checked) {
        const bySlug = new Map(
          defaults.map((row) => {
            return [row.connectorSlug, checked.get(row.id)];
          }),
        );
        return items.flatMap((item) => {
          const account = bySlug.get(item.slug);
          if (!account && saved.has(item.slug)) {
            return [];
          }
          return [withMemberAccount(item, account ?? null)];
        });
      }
    }
    const projected = await Promise.all(
      items.map(async (connector) => {
        if (!saved.has(connector.slug)) {
          return withConnectorCompletion(connector);
        }
        const response = await accept(
          accounts.connections({
            query: {
              kind: "builtin",
              connectorSlug: connector.slug,
              limit: 1,
              includeScopeMismatch: "true",
            },
          }),
          [200, 404],
        );
        if (
          response.status === 404 ||
          (!response.body.defaultConnection &&
            response.body.connections.length > 0)
        ) {
          return null;
        }
        return withMemberAccount(connector, response.body.defaultConnection);
      }),
    );
    return projected.flatMap((connector) => {
      return connector ? [connector] : [];
    });
  });
}

export const builtinConnectorsReloadVersion$ = computed((get) => {
  return (
    get(internalReloadBuiltinConnectors$) +
    get(builtinConnectorAccountProjectionVersion$)
  );
});

/** Catalog metadata for display, loaded independently of account readiness. */
export const connectorCatalogStatusBySlug$ = computed(async (get) => {
  get(builtinConnectorsReloadVersion$);
  await get(featureSwitches$);

  const createClient = get(apiClient$);
  const client = createClient(connectorCatalogContract);
  const result = await accept(client.status(), [200]);
  return new Map(
    result.body.connectors.map((connector) => {
      return [connector.slug, withConnectorCompletion(connector)];
    }),
  );
});

/**
 * Every connector that connects in one browser step, each with what its card
 * draws and what starting the connection from one click needs.
 */
export const oneClickConnectorCatalog$ = withBuiltinConnectorDefaults(
  computed(async (get) => {
    get(builtinConnectorsReloadVersion$);
    await get(featureSwitches$);

    const createClient = get(apiClient$);
    const client = createClient(connectorCatalogContract);
    const result = await accept(client.oneClick(), [200]);
    return result.body.connectors;
  }),
);

export const CONNECTOR_CATALOG_SEARCH_DEBOUNCE_MS = 200;

/**
 * Coalesce rapid search input into one discovery lookup after a quiet pause.
 * Direct URL or state changes that bypass `scheduleKeyword$` resolve without waiting.
 */
export function createDebouncedCatalogKeyword(
  delayMs = CONNECTOR_CATALOG_SEARCH_DEBOUNCE_MS,
) {
  // A canceled search belongs to its page. Replacing a keystroke must not
  // briefly expose the previous URL keyword as an immediate lookup.
  const pendingKeyword$ = state<{
    readonly keyword: string;
    readonly promise: Promise<string>;
  } | null>(null);
  const reset$ = resetSignal();
  const resolveKeyword$ = command(
    (_context, keyword: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      return keyword;
    },
  );
  const schedule$ = debounceCommand(resolveKeyword$, delayMs);

  const scheduleKeyword$ = command(
    ({ get, set }, keyword: string, signal: AbortSignal): void => {
      signal.throwIfAborted();
      const debounceSignal = set(reset$, signal);
      const promise = set(schedule$, keyword, debounceSignal);
      detach(promise, Reason.DomCallback);
      set(pendingKeyword$, { keyword, promise });
      debounceSignal.addEventListener(
        "abort",
        () => {
          if (signal.aborted && get(pendingKeyword$)?.promise === promise) {
            set(pendingKeyword$, null);
          }
        },
        { once: true },
      );
    },
  );

  const cancel$ = command(({ set }) => {
    set(reset$);
    set(pendingKeyword$, null);
  });

  const debouncedFor = (
    source$: Computed<string>,
  ): Computed<Promise<string>> => {
    return computed((get) => {
      const current = get(source$);
      const pending = get(pendingKeyword$);
      if (pending !== null && pending.keyword === current) {
        return pending.promise;
      }
      return Promise.resolve(current);
    });
  };

  return {
    scheduleKeyword$,
    cancel$,
    debouncedFor,
  };
}

/**
 * Discovery for a browse surface. A category, when one is chosen, is asked for
 * by name so the response holds the whole category rather than the slice the
 * unfiltered call returns for every category.
 */
export function relatedConnectorCatalog(
  keyword$: Computed<string | Promise<string>>,
  category$?: Computed<string | null>,
): Computed<Promise<PublicConnectorCatalogDiscoveryResponse>> {
  return computed(async (get) => {
    get(builtinConnectorsReloadVersion$);
    const pendingKeyword = get(keyword$);
    const category = category$ ? get(category$) : null;
    await get(featureSwitches$);
    const keyword = (await pendingKeyword).trim();
    const createClient = get(apiClient$);
    const client = createClient(connectorCatalogContract);
    const result = await accept(
      client.discovery({
        query: {
          ...(keyword ? { keyword } : {}),
          ...(!keyword && category ? { category } : {}),
        },
      }),
      [200],
    );
    return result.body;
  });
}

export function connectorCatalogItemBySlug(
  connectorSlug: ConnectorSlug,
  reload$?: State<number>,
): Computed<Promise<PlatformConnectorCatalogStatusItem | null>> {
  return computed(async (get) => {
    get(reload$ ?? builtinConnectorsReloadVersion$);
    await get(featureSwitches$);
    const createClient = get(apiClient$);
    const client = createClient(connectorCatalogContract);
    const result = await accept(
      client.get({ params: { connectorSlug } }),
      [200, 404],
    );
    return result.status === 200
      ? withConnectorCompletion(result.body.connector)
      : null;
  });
}

/**
 * The catalog entry for whichever connector `connectorSlug$` currently names.
 * The per-slug lookup is rebuilt only when the slug changes, so a single-item
 * surface loads the one entry it shows instead of the full catalog status.
 */
export function connectorCatalogItemForSlug(
  connectorSlug$: Computed<ConnectorSlug | null>,
): Computed<Promise<PlatformConnectorCatalogStatusItem | null>> {
  const lookup$ = computed((get) => {
    const connectorSlug = get(connectorSlug$);
    return connectorSlug === null
      ? null
      : connectorCatalogItemBySlug(connectorSlug);
  });
  return computed(async (get) => {
    const item$ = get(lookup$);
    return item$ === null ? null : await get(item$);
  });
}

/**
 * Catalog entries for a short list of connectors, one per-slug lookup each.
 * Meant for a handful of slugs; a surface listing many belongs on an endpoint
 * of its own.
 */
export function connectorCatalogItemsForSlugs(
  connectorSlugs$: Computed<readonly ConnectorSlug[]>,
): Computed<Promise<readonly PlatformConnectorCatalogStatusItem[]>> {
  // Joined, so an equal list recomputed from its source keeps its lookups.
  const key$ = computed((get) => {
    return get(connectorSlugs$).join(",");
  });
  const lookups$ = computed((get) => {
    const key = get(key$);
    return key === ""
      ? []
      : key.split(",").map((connectorSlug) => {
          return connectorCatalogItemBySlug(connectorSlug);
        });
  });
  return computed(async (get) => {
    const pending = get(lookups$).map((lookup$) => {
      return get(lookup$);
    });
    const items = await Promise.all(pending);
    return items.flatMap((item) => {
      return item ? [item] : [];
    });
  });
}

/**
 * Trigger a reload of connectors data.
 */
export const reloadBuiltinConnectors$ = command(({ set }) => {
  set(reloadUserConnectedConnectors$);
  set(internalReloadBuiltinConnectors$, (x) => {
    return x + 1;
  });
});

/** Visible connector surfaces own the subscription to connector changes. */
export const subscribeBuiltinConnectorChanges$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "member",
        topic: "connector:changed",
        invalidations: [reloadBuiltinConnectors$],
      },
      signal,
    );
  },
);
