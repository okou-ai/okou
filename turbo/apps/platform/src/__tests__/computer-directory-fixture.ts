import {
  remoteDeviceSyncContract,
  type RemoteDevicePage,
  type RemoteDeviceRow,
} from "@okouai/api-contracts/contracts/remote-device-sync";
import {
  remoteDevicesContract,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import { mockedClerk } from "./mock-auth.ts";

interface Directory {
  devices: RemoteDeviceWireItem[];
}

// Page fixtures describe visible computers. Owned rows advance the cursor;
// shared devices are served from GET /api/remote-devices/shared (and also
// included on sync?live=1 for backward-compatible clients).
export function mockDeviceDirectory(
  context: TestContext,
  read: () => Directory | Promise<Directory>,
) {
  let throughSeq = 0;
  let snapshots = new Map<string, string>();
  context.mocks.api(
    remoteDeviceSyncContract.read,
    async ({ query, respond }) => {
      const { devices } = await read();
      const reset = query.since !== throughSeq;
      const page = computerPage(devices, reset, query.live !== "owned");
      const next = new Map(
        page.upserts.map((row) => [row.id, JSON.stringify(row)]),
      );
      if (!reset) {
        page.upserts = page.upserts.filter(
          (row) => snapshots.get(row.id) !== next.get(row.id),
        );
        page.deletes = [...snapshots.keys()].filter((id) => !next.has(id));
      }
      snapshots = next;
      throughSeq += page.upserts.length + page.deletes.length;
      return respond(200, { ...page, throughSeq });
    },
  );
  context.mocks.api(remoteDevicesContract.shared, async ({ respond }) => {
    const { devices } = await read();
    return respond(200, {
      devices: devices.filter((device) => device.sharedWithMe),
    });
  });
}

export function computerPage(
  devices: RemoteDeviceWireItem[],
  reset: boolean,
  includeShared = true,
): RemoteDevicePage {
  const userId = mockedClerk.user?.id;
  const orgId = mockedClerk.organization?.id;
  if (!userId || !orgId) {
    throw new Error("A computer directory requires a signed-in workspace");
  }
  const upserts: RemoteDeviceRow[] = [];
  const live: NonNullable<RemoteDevicePage["live"]> = { owned: [], shared: [] };
  for (const device of devices) {
    if (device.sharedWithMe) {
      if (includeShared) {
        live.shared.push(device);
      }
      continue;
    }
    const {
      displayName,
      sharedWithMe: _shared,
      connections,
      ...owned
    } = device;
    upserts.push({
      id: device.id,
      displayName,
      hostKind: connections[0]?.kind ?? "desktop",
      appVersion: "1.0.0",
      osVersion: "macOS",
      supportedCapabilities: [],
      ...(device.sharing ? { sharing: device.sharing } : {}),
    });
    live.owned.push({
      ...owned,
      connections: connections.map(
        ({ displayName: _title, ...connection }) => connection,
      ),
    });
  }
  return {
    userId,
    orgId,
    throughSeq: 0,
    reset,
    more: false,
    upserts,
    deletes: [],
    live,
  };
}
