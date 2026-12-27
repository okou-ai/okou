import { command, computed, state } from "ccstate";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import { toast } from "@okouai/ui/components/ui/sonner";
import { accept } from "../../../lib/accept.ts";
import { apiClient$ } from "../../api-client.ts";
import { reverify$ } from "../../reverification.ts";
import { permissionChangeRequiresVerification } from "../../user-permission-grants.ts";
import { onRef } from "../../utils.ts";
import {
  closeConnectorAccessManagement$,
  managedConnectorAccessTarget$,
} from "./connector-access-management.ts";
import { refreshPermissionDrawer$ } from "./permissions-dialog.ts";
import { connectorPermissionDraftChanges } from "./permission-grant-save.ts";
import type {
  PermissionDrawerChanges,
  PermissionDrawerSession,
  PermissionDrawerSnapshot,
} from "./permission-drawer-session.ts";

const reload$ = state(0);
const snapshot$ = computed(
  async (get): Promise<PermissionDrawerSnapshot | null> => {
    const target = get(managedConnectorAccessTarget$);
    if (!target) {
      return null;
    }
    get(reload$);
    const client = get(apiClient$);
    const [rules, catalog] = await Promise.all([
      accept(
        client(connectorPermissionsContract).get({ query: target }),
        [200],
      ),
      accept(
        client(connectorCatalogContract).permissions({
          params: { connectorSlug: target.connectorSlug },
        }),
        [200, 404],
      ),
    ]);
    if (
      catalog.status !== 200 ||
      catalog.body.permissions.connectorSlug !== target.connectorSlug
    ) {
      return null;
    }
    return {
      metadata: catalog.body.permissions,
      grants: rules.body.grants.map((grant) => {
        return { ...grant, connectorSlug: target.connectorSlug };
      }),
    };
  },
);

const save$ = command(
  async ({ get, set }, args: PermissionDrawerChanges, signal: AbortSignal) => {
    const target = get(managedConnectorAccessTarget$);
    const pending = get(snapshot$);
    const before = await pending;
    signal.throwIfAborted();
    if (!target || before?.metadata !== args.metadata) {
      return false;
    }
    const changes = connectorPermissionDraftChanges(args);
    if (
      permissionChangeRequiresVerification(changes) &&
      !(await set(reverify$, signal))
    ) {
      return false;
    }
    signal.throwIfAborted();
    if (get(snapshot$) !== pending) {
      return false;
    }

    const result = await accept(
      get(apiClient$)(connectorPermissionsContract).apply({
        body: { target, ...changes },
        fetchOptions: { signal },
      }),
      [200, 400],
      signal,
    );
    signal.throwIfAborted();
    if (get(snapshot$) !== pending) {
      return false;
    }
    if (result.status === 200) {
      return true;
    }

    // A rejected edit can refer to a removed tool. Keep only the edits still valid.
    toast.error(result.body.error.message);
    set(reload$, (value) => {
      return value + 1;
    });
    const after = await get(snapshot$);
    signal.throwIfAborted();
    if (after) {
      set(refreshPermissionDrawer$, before, after);
    }
    return false;
  },
);

export const connectorPermissionDrawer = {
  snapshot$,
  save$,
  close$: closeConnectorAccessManagement$,
} satisfies PermissionDrawerSession;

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

export const connectorDialogFocus = createDialogFocus();
