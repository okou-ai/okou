import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import {
  connectorCatalogItemBySlug,
  withMemberAccount,
} from "../external/connectors.ts";
import { builtinConnectorAccountProjectionVersion$ } from "../okou-page/connector-account-projection.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";

export interface SharedBuiltinConnectorReaders {
  readonly accessEventRevision$: Computed<number>;
  readonly bumpAccessEvent$: Command<void, []>;
  readonly slugRevision: (slug: ConnectorSlug) => Computed<number>;
  readonly catalogItem: (
    slug: ConnectorSlug,
  ) => Computed<Promise<PlatformConnectorCatalogStatusItem | null>>;
  readonly connection: (
    slug: ConnectorSlug,
    connectionId: string,
  ) => Computed<Promise<ConnectorAccountConnection | null>>;
  readonly bumpConnection$: Command<
    void,
    [slug: ConnectorSlug, connectionId: string]
  >;
  readonly hasConnection: (
    slug: ConnectorSlug,
    connectionId: string,
  ) => boolean;
  readonly subscribe$: Command<void, [AbortSignal]>;
}

function getOrCreateRevisionState<K>(
  revisions: Map<K, State<number>>,
  key: K,
): State<number> {
  let revision$ = revisions.get(key);
  if (!revision$) {
    revision$ = state(0);
    revisions.set(key, revision$);
  }
  return revision$;
}

function createBuiltinCatalogItemComputed(
  slug: ConnectorSlug,
  revision$: State<number>,
): Computed<Promise<PlatformConnectorCatalogStatusItem | null>> {
  const definition$ = connectorCatalogItemBySlug(slug);
  return computed(async (get) => {
    get(revision$);
    get(builtinConnectorAccountProjectionVersion$);
    const definition = await get(definition$);
    if (!definition) {
      return null;
    }
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connections({
        query: {
          kind: "builtin",
          connectorSlug: slug,
          limit: 1,
          includeScopeMismatch: "true",
        },
      }),
      [200],
    );
    return withMemberAccount(definition, result.body.defaultConnection);
  });
}

function createBuiltinConnectionComputed(
  slug: ConnectorSlug,
  normalizedId: string,
  deps: {
    readonly slugRevision$: State<number>;
    readonly connectionRevision$: State<number>;
    readonly accessEventRevision$: State<number>;
    readonly accessRevision$: Computed<string> | undefined;
  },
): Computed<Promise<ConnectorAccountConnection | null>> {
  return computed(async (get) => {
    get(deps.slugRevision$);
    get(deps.connectionRevision$);
    get(deps.accessEventRevision$);
    if (deps.accessRevision$) {
      get(deps.accessRevision$);
    }
    get(builtinConnectorAccountProjectionVersion$);
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connection({
        params: { connectionId: normalizedId },
        query: { kind: "builtin", connectorSlug: slug },
      }),
      [200, 404],
    );
    return result.status === 200 ? result.body : null;
  });
}

export function createSharedBuiltinConnectorReaders(
  accessRevisionForSlug?: (slug: ConnectorSlug) => Computed<string> | undefined,
): SharedBuiltinConnectorReaders {
  const accessEventRevisionState$ = state(0);
  const accessEventRevision$ = computed((get) => {
    return get(accessEventRevisionState$);
  });
  const revisionsBySlug = new Map<ConnectorSlug, State<number>>();
  const slugRevisionViews = new Map<ConnectorSlug, Computed<number>>();
  const catalogItemsBySlug = new Map<
    ConnectorSlug,
    Computed<Promise<PlatformConnectorCatalogStatusItem | null>>
  >();
  const connectionRevisions = new Map<string, State<number>>();
  const connectionsByKey = new Map<
    string,
    Computed<Promise<ConnectorAccountConnection | null>>
  >();
  const subscribed$ = state(false);

  const connectionKeyFor = (slug: ConnectorSlug, connectionId: string) => {
    return `${slug}:${connectionId.toLowerCase()}`;
  };
  const slugRevisionState = (slug: ConnectorSlug) => {
    return getOrCreateRevisionState(revisionsBySlug, slug);
  };
  const slugRevision = (slug: ConnectorSlug): Computed<number> => {
    let view$ = slugRevisionViews.get(slug);
    if (!view$) {
      const state$ = slugRevisionState(slug);
      view$ = computed((get) => {
        return get(state$);
      });
      slugRevisionViews.set(slug, view$);
    }
    return view$;
  };
  const connectionRevisionFor = (slug: ConnectorSlug, connectionId: string) => {
    return getOrCreateRevisionState(
      connectionRevisions,
      connectionKeyFor(slug, connectionId),
    );
  };
  const bumpAccessEvent$ = command(({ set }) => {
    set(accessEventRevisionState$, (revision) => {
      return revision + 1;
    });
  });
  const bumpConnection$ = command(
    ({ set }, slug: ConnectorSlug, connectionId: string) => {
      set(connectionRevisionFor(slug, connectionId), (revision) => {
        return revision + 1;
      });
    },
  );
  const onConnectorChanged$ = command(({ set }, payload: unknown): boolean => {
    const parsed = connectorChangedPayloadSchema.safeParse(payload);
    if (parsed.success) {
      const revision$ = revisionsBySlug.get(parsed.data.connectorSlug);
      if (revision$) {
        set(revision$, (revision) => {
          return revision + 1;
        });
      }
    }
    return false;
  });
  const subscribe$ = command(({ get, set }, signal: AbortSignal): void => {
    signal.throwIfAborted();
    if (revisionsBySlug.size === 0 || get(subscribed$)) {
      return;
    }
    set(subscribed$, true);
    signal.addEventListener(
      "abort",
      () => {
        set(subscribed$, false);
      },
      { once: true },
    );
    set(
      setAblyPayloadLoop$,
      { topic: "connector:changed", loopCommand$: onConnectorChanged$ },
      signal,
    );
  });

  return {
    accessEventRevision$,
    bumpAccessEvent$,
    slugRevision,
    catalogItem(slug) {
      let catalogItem$ = catalogItemsBySlug.get(slug);
      if (!catalogItem$) {
        catalogItem$ = createBuiltinCatalogItemComputed(
          slug,
          slugRevisionState(slug),
        );
        catalogItemsBySlug.set(slug, catalogItem$);
      }
      return catalogItem$;
    },
    connection(slug, connectionId) {
      const normalizedId = connectionId.toLowerCase();
      const key = connectionKeyFor(slug, normalizedId);
      let connection$ = connectionsByKey.get(key);
      if (!connection$) {
        connection$ = createBuiltinConnectionComputed(slug, normalizedId, {
          slugRevision$: slugRevisionState(slug),
          connectionRevision$: connectionRevisionFor(slug, normalizedId),
          accessEventRevision$: accessEventRevisionState$,
          accessRevision$: accessRevisionForSlug?.(slug),
        });
        connectionsByKey.set(key, connection$);
      }
      return connection$;
    },
    bumpConnection$,
    hasConnection(slug, connectionId) {
      return connectionsByKey.has(connectionKeyFor(slug, connectionId));
    },
    subscribe$,
  };
}
