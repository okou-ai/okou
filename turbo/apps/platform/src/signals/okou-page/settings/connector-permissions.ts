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
): Promise<PlatformConnectorPermissionMetadata | null> {
  const result = await accept(
    client(connectorCatalogContract).permissions({
      params: { connectorSlug: entry.target.connectorSlug },
    }),
    [200, 404],
  );
  return result.status === 200 &&
    result.body.permissions.connectorSlug === entry.target.connectorSlug
    ? result.body.permissions
    : null;
}

async function readPermissionSnapshot(
  client: ApiClientFactory,
  entry: ConnectorPermissionsTarget,
  owner: symbol,
): Promise<PermissionDrawerSnapshot | null> {
  const [result, metadata] = await Promise.all([
    accept(
      client(connectorPermissionsContract).get({
        query: entry.target,
      }),
      [200],
    ),
    readPermissionMetadata(client, entry),
  ]);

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
}

function createDialogFocus() {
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
  return { bindDialog$, initialFocus$ };
}

/** `dismiss$` closes the owner's surface once the rules are saved. */
export function createConnectorPermissionsSignals(
  entry: ConnectorPermissionsTarget,
  dismiss$: Command<void, []>,
) {
  const visit$ = state<symbol | null>(null);
  const owner$ = computed((get) => {
    get(authenticatedSessionKey$);
    return get(visit$) ? Symbol() : null;
  });
  const resetOwner$ = resetSignal();
  const resetSave$ = resetSignal();
  const revision$ = state(0);
  const snapshot$ = computed(
    async (get): Promise<PermissionDrawerSnapshot | null> => {
      const owner = get(owner$);
      if (!owner) {
        return null;
      }
      get(revision$);
      return await readPermissionSnapshot(get(apiClient$), entry, owner);
    },
  );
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
    set(visit$, Symbol());
    owner.addEventListener(
      "abort",
      () => {
        set(resetSave$);
        set(visit$, null);
      },
      { once: true },
    );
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
  const save$ = command(
    async (
      { get, set },
      args: PermissionDrawerChanges,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const changes = connectorPermissionDraftChanges(args);
      const owner = get(owner$);
      if (!owner) {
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
      if (get(owner$) !== owner) {
        return false;
      }
      const saveSignal = set(resetSave$, signal);
      const result = await accept(
        get(apiClient$)(connectorPermissionsContract).apply({
          body: { target: entry.target, ...changes },
          fetchOptions: { signal: saveSignal },
        }),
        [200, 400],
        saveSignal,
      );
      signal.throwIfAborted();
      saveSignal.throwIfAborted();
      if (get(owner$) !== owner) {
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
  return {
    open$,
    close$: command(({ set }) => {
      set(resetOwner$);
    }),
    permissionDrawer: {
      snapshot$,
      save$,
      close$: dismiss$,
    } satisfies PermissionDrawerSession,
    ...createDialogFocus(),
  };
}
