import { apiClient$ } from "../api-client.ts";
import {
  permissionActionTarget,
  verifyPermissionCallbackThread,
} from "../permission-allow/permission-action-target.ts";
import {
  recordedCardCallback$,
  type CardInputReceipts,
  withCardReceipt,
  runChatActionCallback$,
} from "./action-callback.ts";
import { command, computed, state } from "ccstate";

import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import {
  findPermissionInMetadata,
  permissionMetadataForApproval,
  resolveUserPermissionGrantPolicy,
  permissionGrantsForConnectors,
  applyUserPermissionGrants$,
} from "../permission-allow/permission-allow-signals.ts";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "../connector-domain.ts";
import { DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN } from "../permission-allow/permission-grant-expiration.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import {
  permissionBatchActionResourceKey,
  type PermissionBatchActionDescriptor,
} from "./permission-batch-action-block.ts";

function createBatchResources(descriptor: PermissionBatchActionDescriptor) {
  const target$ = permissionActionTarget(descriptor.owner, descriptor.threadId);
  const grants$ = permissionGrantsForConnectors(
    descriptor.items.map((item) => {
      return item.connectorSlug;
    }),
  );
  const metadataResources = [
    ...new Set(
      descriptor.items.map((item) => {
        return item.connectorSlug;
      }),
    ),
  ].map((connectorSlug) => {
    return permissionMetadataForApproval(connectorSlug);
  });
  const metadata$ = computed(
    async (get): Promise<readonly PlatformConnectorPermissionMetadata[]> => {
      const metadata = await Promise.all(
        metadataResources.map((resource$) => {
          return get(resource$);
        }),
      );
      const present: PlatformConnectorPermissionMetadata[] = [];
      for (const entry of metadata) {
        if (!entry) {
          throw new Error("Permission metadata is unavailable");
        }
        present.push(entry);
      }
      for (const item of descriptor.items) {
        const entry = present.find((candidate) => {
          return candidate.connectorSlug === item.connectorSlug;
        });
        if (!entry || !findPermissionInMetadata(entry, item.permission)) {
          throw new Error("Requested permission is unavailable");
        }
      }
      return present;
    },
  );
  return { target$, grants$, metadata$ };
}
type BatchResources = ReturnType<typeof createBatchResources>;

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.expiresIn$
function createBatchState(descriptor: PermissionBatchActionDescriptor) {
  const expiresIn$ = state<UserPermissionGrantExpiresIn>(
    descriptor.expiresIn ?? DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN,
  );
  const dismissed$ = state(false);
  const setExpiresIn$ = command(
    ({ set }, value: UserPermissionGrantExpiresIn) => {
      set(expiresIn$, value);
    },
  );
  const dismiss$ = command(({ set }) => {
    set(dismissed$, true);
  });
  return {
    expiresIn$,
    dismissed$,
    setExpiresIn$,
    dismiss$,
  };
}
type BatchState = ReturnType<typeof createBatchState>;

function missingPermissionGroups(
  descriptor: PermissionBatchActionDescriptor,
  grants: readonly PlatformUserPermissionGrant[],
  metadata: readonly PlatformConnectorPermissionMetadata[],
  expiresIn: UserPermissionGrantExpiresIn,
) {
  return metadata.flatMap((entry) => {
    const missing = descriptor.items.filter((item) => {
      return (
        item.connectorSlug === entry.connectorSlug &&
        resolveUserPermissionGrantPolicy(grants, entry, item.permission) !==
          "allow"
      );
    });
    return missing.length
      ? [
          {
            metadata: entry,
            grants: missing.map((item) => {
              return {
                permission: item.permission,
                action: "allow" as const,
                expiresIn,
              };
            }),
          },
        ]
      : [];
  });
}

function mergeBatchAcknowledgements(
  groups: ReturnType<typeof missingPermissionGroups>,
  previous: readonly PlatformUserPermissionGrant[],
  returned: readonly PlatformUserPermissionGrant[],
): readonly PlatformUserPermissionGrant[] {
  // The response can contain only changed grants. Require every requested
  // change to be acknowledged before merging with the unchanged read snapshot.
  for (const group of groups) {
    for (const requested of group.grants) {
      const grant = returned.find((candidate) => {
        return (
          candidate.connectorSlug === group.metadata.connectorSlug &&
          candidate.permission === requested.permission
        );
      });
      if (!grant || grant.action !== "allow") {
        throw new Error(
          "Batch permission response did not acknowledge every grant",
        );
      }
    }
  }
  return [
    ...previous.filter((grant) => {
      return !returned.some((candidate) => {
        return (
          candidate.connectorSlug === grant.connectorSlug &&
          candidate.permission === grant.permission
        );
      });
    }),
    ...returned,
  ];
}

function createBatchSaveCommand(
  descriptor: PermissionBatchActionDescriptor,
  resources: BatchResources,
  local: BatchState,
) {
  const callbackIds = descriptor.callbackIds ?? {
    clientEventId: crypto.randomUUID(),
    chatThreadSortEventId: crypto.randomUUID(),
  };
  const performSave$ = command(
    async (
      { get, set },
      metadata: readonly PlatformConnectorPermissionMetadata[],
      signal: AbortSignal,
    ): Promise<boolean> => {
      const expiresIn = get(local.expiresIn$);
      signal.throwIfAborted();
      if (get(local.dismissed$)) {
        return false;
      }
      // Skip grants already made elsewhere, but keep the catalog the member saw.
      const [, grants] = await Promise.all([
        get(resources.target$),
        get(resources.grants$),
      ]);
      signal.throwIfAborted();
      if (descriptor.threadId) {
        await verifyPermissionCallbackThread(
          get(apiClient$),
          descriptor.threadId,
          signal,
        );
      }
      if (await set(recordedCardCallback$, descriptor, signal)) {
        return true;
      }
      const groups = missingPermissionGroups(
        descriptor,
        grants,
        metadata,
        expiresIn,
      );
      let acknowledged = grants;

      signal.throwIfAborted();
      if (groups.length) {
        const saved: PlatformUserPermissionGrant[] = [];
        for (const group of groups) {
          const applied = await set(
            applyUserPermissionGrants$,
            {
              owner: descriptor.owner,
              ...group,
            },
            signal,
          );
          if (!applied) {
            return false;
          }
          saved.push(...applied);
          if (descriptor.receipt && get(descriptor.receipt.status$)) {
            return true;
          }
        }
        acknowledged = mergeBatchAcknowledgements(groups, grants, saved);
      }
      if (
        !descriptor.items.every((item) => {
          const entry = metadata.find((candidate) => {
            return candidate.connectorSlug === item.connectorSlug;
          });
          return Boolean(
            entry &&
            resolveUserPermissionGrantPolicy(
              acknowledged,
              entry,
              item.permission,
            ) === "allow",
          );
        })
      ) {
        throw new Error(
          "Batch permission response does not allow the requested permissions",
        );
      }
      if (descriptor.threadId && descriptor.callbackPrompt) {
        await set(
          runChatActionCallback$,
          {
            threadId: descriptor.threadId,
            callbackPrompt: descriptor.callbackPrompt,
            callbackIds,
          },
          signal,
        );
      }
      return true;
    },
  );
  return performSave$;
}

/** Constructed by the thread registry or route graph, never during React render. */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.expiresIn$
export function createPermissionBatchSignals(
  descriptor: PermissionBatchActionDescriptor,
) {
  const resources = createBatchResources(descriptor);
  const local = createBatchState(descriptor);
  const save$ = createBatchSaveCommand(descriptor, resources, local);
  // Repeated links share the action, but each trigger owns its own dialog.
  // Only the session that submitted a save may close on its completion.
  const dialogSession$ = state<symbol | null>(null);
  const onDialogOpenChange$ = command(({ set }, open: boolean) => {
    set(dialogSession$, open ? Symbol() : null);
  });
  const confirm$ = command(
    async (
      { get, set },
      metadata: readonly PlatformConnectorPermissionMetadata[],
      closeDialog: (() => void) | undefined,
      signal: AbortSignal,
    ) => {
      const session = get(dialogSession$);
      const allowed = await set(save$, metadata, signal);
      signal.throwIfAborted();
      if (allowed && session && get(dialogSession$) === session) {
        closeDialog?.();
      }
      return allowed;
    },
  );
  return {
    onDialogOpenChange$,
    ...descriptor,
    descriptor,
    ...resources,
    expiresIn$: local.expiresIn$,
    dismissed$: local.dismissed$,
    setExpiresIn$: local.setExpiresIn$,
    dismiss$: local.dismiss$,
    confirm$,
  };
}

export type PermissionBatchSignals = ReturnType<
  typeof createPermissionBatchSignals
>;

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.register$.result.expiresIn$
export function createPermissionBatchCardSignalsRegistry(
  receipts$: CardInputReceipts,
) {
  return createCardSignalsRegistry(
    (descriptor: PermissionBatchActionDescriptor) => {
      return (
        descriptor.callbackIds?.clientEventId ??
        permissionBatchActionResourceKey(descriptor)
      );
    },
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.expiresIn$
    (descriptor) => {
      return createPermissionBatchSignals(
        withCardReceipt(descriptor, receipts$),
      );
    },
  );
}
