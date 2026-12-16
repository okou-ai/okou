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
  readonly attachAccessRevision$: Command<
    void,
    [
      slug: ConnectorSlug,
      connectionId: string,
      accessRevision$: Computed<string>,
    ]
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

function getOrCreateAccessRevisionRef(
  revisions: Map<string, State<Computed<string> | undefined>>,
  key: string,
): State<Computed<string> | undefined> {
  let ref$ = revisions.get(key);
  if (!ref$) {
    ref$ = state<Computed<string> | undefined>(undefined);
    revisions.set(key, ref$);
  }
  return ref$;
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
    readonly accessRevisionRef$: State<Computed<string> | undefined>;
  },
): Computed<Promise<ConnectorAccountConnection | null>> {
  return computed(async (get) => {
    get(deps.slugRevision$);
    get(deps.connectionRevision$);
    const accessRevision$ = get(deps.accessRevisionRef$);
    if (accessRevision$) {
      get(accessRevision$);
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

function connectionKeyFor(slug: ConnectorSlug, connectionId: string): string {
  return `${slug}:${connectionId.toLowerCase()}`;
}

function createConnectorChangedSubscription(
  revisionsBySlug: Map<ConnectorSlug, State<number>>,
): Command<void, [AbortSignal]> {
  const subscribed$ = state(false);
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
  return command(({ get, set }, signal: AbortSignal): void => {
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
}

export function createSharedBuiltinConnectorReaders(): SharedBuiltinConnectorReaders {
  const revisionsBySlug = new Map<ConnectorSlug, State<number>>();
  const slugRevisionViews = new Map<ConnectorSlug, Computed<number>>();
  const catalogItemsBySlug = new Map<
    ConnectorSlug,
    Computed<Promise<PlatformConnectorCatalogStatusItem | null>>
  >();
  const connectionRevisions = new Map<string, State<number>>();
  const connectionAccessRevisions = new Map<
    string,
    State<Computed<string> | undefined>
  >();
  const connectionsByKey = new Map<
    string,
    Computed<Promise<ConnectorAccountConnection | null>>
  >();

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
  const accessRevisionRefFor = (slug: ConnectorSlug, connectionId: string) => {
    return getOrCreateAccessRevisionRef(
      connectionAccessRevisions,
      connectionKeyFor(slug, connectionId),
    );
  };
  const bumpConnection$ = command(
    ({ set }, slug: ConnectorSlug, connectionId: string) => {
      set(connectionRevisionFor(slug, connectionId), (revision) => {
        return revision + 1;
      });
    },
  );
  const attachAccessRevision$ = command(
    (
      { get, set },
      slug: ConnectorSlug,
      connectionId: string,
      accessRevision$: Computed<string>,
    ) => {
      const ref$ = accessRevisionRefFor(slug, connectionId);
      if (!get(ref$)) {
        set(ref$, accessRevision$);
      }
    },
  );
  const subscribe$ = createConnectorChangedSubscription(revisionsBySlug);

  return {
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
          accessRevisionRef$: accessRevisionRefFor(slug, normalizedId),
        });
        connectionsByKey.set(key, connection$);
      }
      return connection$;
    },
    bumpConnection$,
    attachAccessRevision$,
    hasConnection(slug, connectionId) {
      return connectionsByKey.has(connectionKeyFor(slug, connectionId));
    },
    subscribe$,
  };
}
