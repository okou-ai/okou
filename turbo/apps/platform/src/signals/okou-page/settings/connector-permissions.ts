import { permissionChangeRequiresVerification } from "../../user-permission-grants.ts";
import { authenticatedSessionKey$ } from "../../auth.ts";
import { setAblyLoop$ } from "../../realtime.ts";
import { refreshPermissionDrawer$ } from "./permissions-dialog.ts";
import { reverify$ } from "../../reverification.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command } from "ccstate";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import { accept } from "../../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../../api-client.ts";
import type { ApplyConnectorPermissions } from "@okouai/api-contracts/contracts/connector-permissions";
import type { PlatformConnectorPermissionMetadata } from "../../connector-domain.ts";
import { onRef, resetSignal } from "../../utils.ts";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorPermissionDraftChanges } from "./permission-grant-save.ts";
import type {
  PermissionDrawerChanges,
  PermissionDrawerSession,
  PermissionDrawerSnapshot,
} from "./permission-drawer-session.ts";

export interface ConnectorPermissionsTarget {
  readonly target: Extract<ConnectorAccountTarget, { kind: "builtin" }>;
  readonly label: string;
}

async function readPermissionMetadata(
  client: ApiClientFactory,
  entry: ConnectorPermissionsTarget,
  signal: AbortSignal,
): Promise<PlatformConnectorPermissionMetadata | null> {
  const result = await accept(
    client(connectorCatalogContract).permissions({
      params: { connectorSlug: entry.target.connectorSlug },
      fetchOptions: { signal },
    }),
    [200, 404],
    signal,
  );
  return result.status === 200 &&
    result.body.permissions.connectorSlug === entry.target.connectorSlug
    ? result.body.permissions
    : null;
}

function permissionRequests(
  entry: ConnectorPermissionsTarget,
  ownerSignal: AbortSignal,
) {
  return {
    async read(
      client: ApiClientFactory,
      owner: symbol,
    ): Promise<PermissionDrawerSnapshot | null> {
      const [result, metadata] = await Promise.all([
        accept(
          client(connectorPermissionsContract).get({
            query: entry.target,
            fetchOptions: { signal: ownerSignal },
          }),
          [200],
          ownerSignal,
        ),
        readPermissionMetadata(client, entry, ownerSignal),
      ]);
      ownerSignal.throwIfAborted();
      if (!metadata) {
        return null;
      }
      return {
        owner,
        metadata,
        grants: result.body.grants.map((grant) => {
          return { ...grant, connectorSlug: metadata.connectorSlug };
        }),
      };
    },
    save: (
      client: ApiClientFactory,
      body: ApplyConnectorPermissions,
      parentSignal: AbortSignal,
    ) => {
      const signal = AbortSignal.any([ownerSignal, parentSignal]);
      return accept(
        client(connectorPermissionsContract).apply({
          body,
          fetchOptions: { signal },
        }),
        [200, 400],
        signal,
      );
    },
  };
}

/** `dismiss$` closes the owner's surface once the rules are saved. */
export function createConnectorPermissionsSignals(
  entry: ConnectorPermissionsTarget,
  dismiss$: Command<void, []>,
) {
  const dialogElement$ = state<HTMLElement | null>(null);
  const bindDialog$ = onRef(
    command(({ set }, element: HTMLElement, signal: AbortSignal) => {
      set(dialogElement$, element);
      signal.addEventListener(
        "abort",
        () => {
          set(dialogElement$, null);
        },
        { once: true },
      );
    }),
  );
  // The loading footer is replaced after the rules arrive. Keep initial focus
  // on the mounted popup so that this replacement cannot drop it onto the page.
  const initialFocus$ = command(({ get }) => {
    return get(dialogElement$) ?? false;
  });
  const openRequests$ = state<ReturnType<typeof permissionRequests> | null>(
    null,
  );
  const requests$ = computed((get) => {
    const requests = get(openRequests$);
    // A session switch starts a new draft even on the same connector.
    get(authenticatedSessionKey$);
    return requests ? { ...requests, owner: Symbol() } : null;
  });
  const resetOwner$ = resetSignal();
  const revision$ = state(0);
  const snapshot$ = computed(async (get) => {
    const requests = get(requests$);
    get(revision$);
    return requests
      ? await requests.read(get(apiClient$), requests.owner)
      : null;
  });
  const refresh$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
    const pending = get(snapshot$);
    const after = await pending;
    signal.throwIfAborted();
    if (after && get(snapshot$) === pending) {
      set(refreshPermissionDrawer$, after);
    }
    return false;
  });
  const open$ = command(({ set }, signal: AbortSignal) => {
    const owner = set(resetOwner$, signal);
    set(openRequests$, permissionRequests(entry, owner));
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "connectorPermissionUpdated",
        loopCommand$: refresh$,
      },
      owner,
    );
  });
  const close$ = command(({ set }) => {
    set(resetOwner$);
    set(openRequests$, null);
  });
  const save$ = command(
    async (
      { get, set },
      args: PermissionDrawerChanges,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const changes = connectorPermissionDraftChanges(args);
      const requests = get(requests$);
      if (!requests) {
        return false;
      }
      if (permissionChangeRequiresVerification(changes)) {
        if (!(await set(reverify$, signal))) {
          return false;
        }
        signal.throwIfAborted();
      }
      if ((await get(snapshot$))?.metadata !== args.metadata) {
        return false;
      }
      signal.throwIfAborted();
      const result = await requests.save(
        get(apiClient$),
        {
          target: entry.target,
          ...changes,
        },
        signal,
      );
      signal.throwIfAborted();
      if (get(requests$) !== requests) {
        return false;
      }
      if (result.status === 400) {
        // A reset can remove a personal tool before its notification arrives.
        // Let the member review the surviving edits before trying again.
        toast.error(result.body.error.message);
        await set(refresh$, signal);
        return false;
      }
      return true;
    },
  );
  const permissionDrawer: PermissionDrawerSession = {
    snapshot$,
    save$,
    close$: dismiss$,
  };
  return {
    open$,
    close$,
    permissionDrawer,
    bindDialog$,
    initialFocus$,
  };
}
