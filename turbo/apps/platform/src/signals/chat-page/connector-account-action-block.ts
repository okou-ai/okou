import { reverify$ } from "../reverification.ts";
import {
  connectorAccountSelectionSchema,
  connectorAccountTargetKey,
} from "@okouai/api-contracts/validators/connector-accounts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type {
  ConnectorAccountConnection,
  ConnectorAccountSelection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";

import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { uuid } from "zod";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import {
  builtinConnectorAccountProjectionVersion$,
  customConnectorAccountProjectionVersion$,
  invalidateConnectorAccountProjection$,
} from "../okou-page/connector-account-projection.ts";
import type { ComposerConnectorSignals } from "../okou-page/connectors.ts";
import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import { setAblyLoop$ } from "../realtime.ts";
import {
  type CardInputReceipts,
  type CardReceipt,
  createCardReceipt,
  chatActionCallbackFromUrl,
  runChatActionCallback$,
} from "./action-callback.ts";
import type {
  ChatActionContext,
  ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import {
  createSharedBuiltinConnectorReaders,
  type SharedBuiltinConnectorReaders,
} from "./shared-builtin-connector-readers.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ConnectorAccountActionDescriptor {
  readonly selection: ConnectorAccountSelection;
  readonly memberApprovalRequestId: string;
  readonly originalUrl: string;
  readonly callbackPrompt: string;
  readonly threadId: string;
}

type ConnectorAccountActionConnector =
  | {
      readonly kind: "builtin";
      readonly icon: PublicConnectorCatalogIcon | undefined;
    }
  | {
      readonly kind: "custom";
      readonly id: string;
      readonly displayName: string | null;
      readonly iconDataUrl: string | null;
    };

export type ConnectorAccountActionStatus =
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "ready";
      readonly account: ConnectorAccountConnection;
      readonly allowed: boolean;
    };

export interface ConnectorAccountActionSignals {
  readonly status$: Computed<Promise<ConnectorAccountActionStatus>>;
  readonly connector$: Computed<Promise<ConnectorAccountActionConnector>>;
  readonly followup$: Computed<CardReceipt | null>;
  readonly confirm$: Command<
    Promise<void>,
    [grantConfirmed: boolean, signal: AbortSignal]
  >;
  readonly subscribe$: Command<void, [AbortSignal]>;
}

type ConnectorAccountActionCardSignalsRegistry = CardSignalsRegistry<
  ConnectorAccountActionDescriptor,
  ConnectorAccountActionSignals
>;

function connectorAccountActionResourceKey(
  descriptor: ConnectorAccountActionDescriptor,
): string {
  const path = `/connectors/accounts/${encodeURIComponent(descriptor.selection.connectionId.toLowerCase())}/member-approval`;
  const targetKey = connectorAccountTargetKey(descriptor.selection.target);
  const params = new URLSearchParams({
    target:
      descriptor.selection.target.kind === "custom"
        ? targetKey.toLowerCase()
        : targetKey,
    threadId: descriptor.threadId.toLowerCase(),
    callbackPrompt: descriptor.callbackPrompt,
    requestId: descriptor.memberApprovalRequestId,
  });
  return `${path}?${params.toString()}`;
}

function selectionFromUrl(
  url: URL,
  connectionId: string,
): ConnectorAccountSelection | null {
  const kind = url.searchParams.get("kind");
  const connectorSlug = url.searchParams.get("connectorSlug");
  const customConnectorId = url.searchParams.get("customConnectorId");
  const target =
    kind === "builtin" && connectorSlug && customConnectorId === null
      ? { kind, connectorSlug }
      : kind === "custom" && customConnectorId && connectorSlug === null
        ? { kind, customConnectorId: customConnectorId.toLowerCase() }
        : null;
  const parsed = connectorAccountSelectionSchema.safeParse({
    connectionId: connectionId.toLowerCase(),
    target,
  });
  return parsed.success ? parsed.data : null;
}

export function parseConnectorAccountActionUrl(
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ConnectorAccountActionDescriptor> {
  const current = url.pathname.match(
    /^\/connectors\/accounts\/([^/]+)\/(select|member-approval)$/u,
  );
  const connectionId = current?.[1];
  if (!connectionId) {
    return { status: "unrelated" };
  }
  if (current[2] !== "member-approval") {
    return { status: "invalid", originalUrl: value };
  }
  const selection = selectionFromUrl(url, connectionId);
  const callback = context ? chatActionCallbackFromUrl(url, context) : null;
  const requestId = uuid().safeParse(url.searchParams.get("requestId"));
  if (
    !context ||
    !selection ||
    !callback?.callbackPrompt ||
    !callback.threadId ||
    !requestId.success
  ) {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      selection,
      memberApprovalRequestId: requestId.data.toLowerCase(),
      originalUrl: value,
      callbackPrompt: callback.callbackPrompt,
      threadId: callback.threadId,
    },
  };
}

// A block names one connector, so it reads that catalog entry rather than the
// whole catalog status.
function builtinActionConnector(
  connectorSlug: ConnectorSlug,
): Computed<Promise<ConnectorAccountActionConnector>> {
  const catalogItem$ = connectorCatalogItemBySlug(connectorSlug);
  return computed(async (get): Promise<ConnectorAccountActionConnector> => {
    return { kind: "builtin", icon: (await get(catalogItem$))?.icon };
  });
}

function customActionConnector(
  customConnectorId: string,
): Computed<Promise<ConnectorAccountActionConnector>> {
  return computed(async (get): Promise<ConnectorAccountActionConnector> => {
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.id === customConnectorId;
    });
    return {
      kind: "custom",
      id: customConnectorId,
      displayName: connector?.displayName ?? null,
      iconDataUrl: connector?.iconDataUrl ?? null,
    };
  });
}

interface SharedConnectorAccountActionReaders {
  readonly hasTarget: (target: ConnectorAccountSelection["target"]) => boolean;
  readonly hasConnection: (selection: ConnectorAccountSelection) => boolean;
  readonly readStatus: (
    descriptor: ConnectorAccountActionDescriptor,
    accessRevision$: Computed<string> | undefined,
  ) => Computed<Promise<ConnectorAccountActionStatus>>;
  readonly bumpTarget$: Command<void, [ConnectorAccountSelection["target"]]>;
  readonly bumpSelection$: Command<void, [ConnectorAccountSelection]>;
  readonly attachAccessRevision$: SharedBuiltinConnectorReaders["attachAccessRevision$"];
  readonly subscribe$: Command<void, [AbortSignal]>;
}

function createSharedConnectorAccountSubscriptions(
  sharedBuiltin: SharedBuiltinConnectorReaders,
  bumpAccess$: Command<boolean, []>,
): Command<void, [AbortSignal]> {
  const accessSubscribed$ = state(false);
  return command(({ get, set }, signal: AbortSignal): void => {
    signal.throwIfAborted();
    if (!get(accessSubscribed$)) {
      set(accessSubscribed$, true);
      signal.addEventListener(
        "abort",
        () => {
          set(accessSubscribed$, false);
        },
        { once: true },
      );
      set(
        setAblyLoop$,
        { topic: "connectorAccountAccessChanged", loopCommand$: bumpAccess$ },
        signal,
      );
    }
    set(sharedBuiltin.subscribe$, signal);
  });
}

function createSharedConnectorAccountPoliciesComputed(
  target: ConnectorAccountSelection["target"],
  deps: {
    readonly accessEventRevision$: State<number>;
    readonly targetRev$: State<number>;
    readonly builtinRev$: Computed<number> | undefined;
    readonly accessRevision$: Computed<string> | undefined;
    readonly projectionVersion$: Computed<number>;
  },
): Computed<
  Promise<
    | readonly { readonly connectionId: string; readonly enabled: boolean }[]
    | null
  >
> {
  return computed(async (get) => {
    get(deps.accessEventRevision$);
    get(deps.targetRev$);
    if (deps.builtinRev$) {
      get(deps.builtinRev$);
    }
    if (deps.accessRevision$) {
      get(deps.accessRevision$);
    }
    get(deps.projectionVersion$);
    const result = await accept(
      get(apiClient$)(chatConnectorAccessContract).accountPolicies({
        query: target,
      }),
      [200, 404],
    );
    return result.status === 200 ? result.body : null;
  });
}

function createSharedConnectorAccountConnectionComputed(
  selection: ConnectorAccountSelection,
  deps: {
    readonly accessEventRevision$: State<number>;
    readonly connectionRev$: State<number>;
    readonly builtinRev$: Computed<number> | undefined;
    readonly accessRevision$: Computed<string> | undefined;
    readonly projectionVersion$: Computed<number>;
  },
): Computed<Promise<ConnectorAccountConnection | null>> {
  return computed(async (get) => {
    get(deps.accessEventRevision$);
    get(deps.connectionRev$);
    if (deps.builtinRev$) {
      get(deps.builtinRev$);
    }
    if (deps.accessRevision$) {
      get(deps.accessRevision$);
    }
    get(deps.projectionVersion$);
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).connection({
        params: { connectionId: selection.connectionId },
        query: selection.target,
      }),
      [200, 404],
    );
    return result.status === 200 ? result.body : null;
  });
}

function getOrCreateRevisionState<K>(
  revisions: Map<K, State<number>>,
  key: K,
): State<number> {
  let rev$ = revisions.get(key);
  if (!rev$) {
    rev$ = state(0);
    revisions.set(key, rev$);
  }
  return rev$;
}

type ConnectorAccountPoliciesComputed = Computed<
  Promise<
    | readonly {
        readonly connectionId: string;
        readonly enabled: boolean;
      }[]
    | null
  >
>;

function customConnectionKey(selection: ConnectorAccountSelection): string {
  return `${connectorAccountTargetKey(selection.target)}:${selection.connectionId.toLowerCase()}`;
}

function createConnectorAccountActionStatusComputed(
  sharedConnection$: Computed<Promise<ConnectorAccountConnection | null>>,
  sharedPolicies$: ConnectorAccountPoliciesComputed,
): Computed<Promise<ConnectorAccountActionStatus>> {
  return computed(async (get): Promise<ConnectorAccountActionStatus> => {
    const [account, policies] = await Promise.all([
      get(sharedConnection$),
      get(sharedPolicies$),
    ]);
    if (!account || !policies) {
      return { kind: "unavailable" };
    }
    const policy = policies.find(({ connectionId }) => {
      return connectionId === account.id;
    });
    return policy
      ? { kind: "ready", account, allowed: policy.enabled }
      : { kind: "unavailable" };
  });
}

type TrackedBuiltinConnection = {
  readonly slug: ConnectorSlug;
  readonly connectionId: string;
};

function trackBuiltinConnection(
  tracked: Map<string, TrackedBuiltinConnection>,
  slug: ConnectorSlug,
  connectionId: string,
): void {
  const normalizedId = connectionId.toLowerCase();
  const key = `${slug}:${normalizedId}`;
  if (!tracked.has(key)) {
    tracked.set(key, { slug, connectionId: normalizedId });
  }
}

function resolveSharedActionConnection(
  selection: ConnectorAccountSelection,
  deps: {
    readonly accessEventRevision$: State<number>;
    readonly builtinRev$: Computed<number> | undefined;
    readonly accessRevision$: Computed<string> | undefined;
    readonly projectionVersion$: Computed<number>;
  },
  stateBag: {
    readonly sharedBuiltin: SharedBuiltinConnectorReaders;
    readonly trackedBuiltinConnections: Map<string, TrackedBuiltinConnection>;
    readonly customConnectionCache: Map<
      string,
      Computed<Promise<ConnectorAccountConnection | null>>
    >;
    readonly customConnectionRevisions: Map<string, State<number>>;
  },
): Computed<Promise<ConnectorAccountConnection | null>> {
  if (selection.target.kind === "builtin") {
    trackBuiltinConnection(
      stateBag.trackedBuiltinConnections,
      selection.target.connectorSlug,
      selection.connectionId,
    );
    return stateBag.sharedBuiltin.connection(
      selection.target.connectorSlug,
      selection.connectionId,
    );
  }
  const key = customConnectionKey(selection);
  let cached = stateBag.customConnectionCache.get(key);
  if (!cached) {
    cached = createSharedConnectorAccountConnectionComputed(selection, {
      ...deps,
      connectionRev$: getOrCreateRevisionState(
        stateBag.customConnectionRevisions,
        key,
      ),
    });
    stateBag.customConnectionCache.set(key, cached);
  }
  return cached;
}

function createSharedConnectorAccountActionReaders(
  sharedBuiltin = createSharedBuiltinConnectorReaders(),
): SharedConnectorAccountActionReaders {
  const accessEventRevision$ = state(0);
  const trackedBuiltinConnections = new Map<string, TrackedBuiltinConnection>();
  const targetRevisions = new Map<string, State<number>>();
  const customConnectionRevisions = new Map<string, State<number>>();
  const policiesCache = new Map<string, ConnectorAccountPoliciesComputed>();
  const customConnectionCache = new Map<
    string,
    Computed<Promise<ConnectorAccountConnection | null>>
  >();

  const targetRevisionFor = (target: ConnectorAccountSelection["target"]) => {
    return getOrCreateRevisionState(
      targetRevisions,
      connectorAccountTargetKey(target),
    );
  };
  const bumpTarget$ = command(
    ({ set }, target: ConnectorAccountSelection["target"]) => {
      set(targetRevisionFor(target), (revision) => {
        return revision + 1;
      });
    },
  );
  const bumpSelection$ = command(
    ({ set }, selection: ConnectorAccountSelection) => {
      set(targetRevisionFor(selection.target), (revision) => {
        return revision + 1;
      });
      if (selection.target.kind === "builtin") {
        set(
          sharedBuiltin.bumpConnection$,
          selection.target.connectorSlug,
          selection.connectionId,
        );
      } else {
        set(
          getOrCreateRevisionState(
            customConnectionRevisions,
            customConnectionKey(selection),
          ),
          (revision) => {
            return revision + 1;
          },
        );
      }
    },
  );
  const bumpAccess$ = command(({ set }): boolean => {
    set(accessEventRevision$, (revision) => {
      return revision + 1;
    });
    for (const { slug, connectionId } of trackedBuiltinConnections.values()) {
      set(sharedBuiltin.bumpConnection$, slug, connectionId);
    }
    return false;
  });
  const subscribe$ = createSharedConnectorAccountSubscriptions(
    sharedBuiltin,
    bumpAccess$,
  );
  const connectionState = {
    sharedBuiltin,
    trackedBuiltinConnections,
    customConnectionCache,
    customConnectionRevisions,
  };

  return {
    hasTarget(target) {
      return policiesCache.has(connectorAccountTargetKey(target));
    },
    hasConnection(selection) {
      return selection.target.kind === "builtin"
        ? sharedBuiltin.hasConnection(
            selection.target.connectorSlug,
            selection.connectionId,
          )
        : customConnectionCache.has(customConnectionKey(selection));
    },
    bumpTarget$,
    bumpSelection$,
    attachAccessRevision$: sharedBuiltin.attachAccessRevision$,
    subscribe$,
    readStatus(descriptor, accessRevision$) {
      const target = descriptor.selection.target;
      const targetKey = connectorAccountTargetKey(target);
      const sharedDeps = {
        accessEventRevision$,
        builtinRev$:
          target.kind === "builtin"
            ? sharedBuiltin.slugRevision(target.connectorSlug)
            : undefined,
        accessRevision$,
        projectionVersion$:
          target.kind === "builtin"
            ? builtinConnectorAccountProjectionVersion$
            : customConnectorAccountProjectionVersion$,
      };

      let policies$ = policiesCache.get(targetKey);
      if (!policies$) {
        policies$ = createSharedConnectorAccountPoliciesComputed(target, {
          ...sharedDeps,
          targetRev$: targetRevisionFor(target),
        });
        policiesCache.set(targetKey, policies$);
      }

      return createConnectorAccountActionStatusComputed(
        resolveSharedActionConnection(
          descriptor.selection,
          sharedDeps,
          connectionState,
        ),
        policies$,
      );
    },
  };
}

export function createConnectorAccountActionSignals(
  descriptor: ConnectorAccountActionDescriptor,
  connector?: ComposerConnectorSignals,
  receipts$?: CardInputReceipts,
  shared = createSharedConnectorAccountActionReaders(),
): ConnectorAccountActionSignals {
  const target = descriptor.selection.target;
  const { threadId, memberApprovalRequestId: requestId } = descriptor;
  const connector$ =
    target.kind === "builtin"
      ? builtinActionConnector(target.connectorSlug)
      : customActionConnector(target.customConnectorId);
  const receipt = createCardReceipt(threadId, requestId, receipts$);
  const localContinued$ = state(false);
  const followup$ = computed((get) => {
    return get(receipt.status$) ?? (get(localContinued$) ? "sent" : null);
  });
  const status$ = shared.readStatus(
    descriptor,
    connector?.chatAccess.targetRevision(target),
  );

  const confirm$ = command(
    async (
      { get, set },
      grantConfirmed: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      if (get(followup$) || (await set(receipt.check$, signal))) {
        return;
      }
      set(shared.bumpSelection$, descriptor.selection);
      const status = await get(status$);
      signal.throwIfAborted();
      if (status.kind !== "ready" || get(followup$)) {
        return;
      }
      const { connectionId } = descriptor.selection;
      if (!status.allowed) {
        if (!grantConfirmed) {
          return;
        }
        await set(reverify$, signal);
        await accept(
          get(apiClient$)(chatConnectorAccessContract).approveAccount({
            params: { connectionId },
            body: { target },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
        set(invalidateConnectorAccountProjection$, target);
        if (get(followup$)) {
          return;
        }
      }
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt: `Before using the approved connector account, run okou connector account switch ${connectorAccountTargetKey(target)} --connection-id ${connectionId}. Then continue: ${descriptor.callbackPrompt}`,
          callbackIds: {
            clientEventId: requestId,
            chatThreadSortEventId: requestId,
          },
        },
        signal,
      );
      set(localContinued$, true);
    },
  );
  return {
    status$,
    connector$,
    confirm$,
    followup$,
    subscribe$: shared.subscribe$,
  };
}

export function createConnectorAccountActionCardSignalsRegistry(
  connector: ComposerConnectorSignals,
  receipts$?: CardInputReceipts,
  sharedBuiltin?: SharedBuiltinConnectorReaders,
): ConnectorAccountActionCardSignalsRegistry {
  const shared = createSharedConnectorAccountActionReaders(sharedBuiltin);
  const registry = createCardSignalsRegistry(
    connectorAccountActionResourceKey,
    (descriptor) => {
      return createConnectorAccountActionSignals(
        descriptor,
        connector,
        receipts$,
        shared,
      );
    },
  );
  const seenKeys = new Set<string>();
  const register$ = command(
    ({ set }, descriptor: ConnectorAccountActionDescriptor) => {
      const key = connectorAccountActionResourceKey(descriptor);
      const isNew = !seenKeys.has(key);
      const hadTarget = shared.hasTarget(descriptor.selection.target);
      const hadConnection = shared.hasConnection(descriptor.selection);
      if (isNew && descriptor.selection.target.kind === "builtin") {
        set(
          shared.attachAccessRevision$,
          descriptor.selection.target.connectorSlug,
          descriptor.selection.connectionId,
          connector.chatAccess.targetRevision(descriptor.selection.target),
        );
      }
      const signals = set(registry.register$, descriptor);
      if (isNew) {
        seenKeys.add(key);
        if (hadConnection) {
          set(shared.bumpSelection$, descriptor.selection);
        } else if (hadTarget) {
          set(shared.bumpTarget$, descriptor.selection.target);
        }
      }
      return signals;
    },
  );
  const subscribe$ = command(({ get, set }, signal: AbortSignal): void => {
    signal.throwIfAborted();
    if (get(registry.values$).length > 0) {
      set(shared.subscribe$, signal);
    }
  });
  return { ...registry, register$, subscribe$ };
}
