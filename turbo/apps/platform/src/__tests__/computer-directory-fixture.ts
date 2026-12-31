import {
  remoteDeviceSyncContract,
  type RemoteDevicePage,
  type RemoteDeviceRow,
} from "@okouai/api-contracts/contracts/remote-device-sync";
import type { RemoteDeviceWireItem } from "@okouai/api-contracts/contracts/remote-devices";
import type { TestContext } from "../signals/__tests__/test-helpers.ts";
import { mockedClerk } from "./mock-auth.ts";

interface Directory {
  devices: RemoteDeviceWireItem[];
}

// Page fixtures describe visible computers. Only personal rows advance the
// cursor. A change to a grant or a share appears on the live page alone.
export function mockDeviceDirectory(
  context: TestContext,
  read: () => Directory | Promise<Directory>,
) {
  let throughSeq = 0;
  let titles = new Map<string, string>();
  context.mocks.api(
    remoteDeviceSyncContract.read,
    async ({ query, respond }) => {
      const { devices } = await read();
      const reset = query.since !== throughSeq;
      const page = computerPage(devices, reset);
      const next = new Map(
        page.upserts.map(({ id, displayName }) => [id, displayName]),
      );
      if (!reset) {
        page.upserts = page.upserts.filter(
          ({ id, displayName }) => titles.get(id) !== displayName,
        );
        page.deletes = [...titles.keys()].filter((id) => !next.has(id));
      }
      titles = next;
      throughSeq += page.upserts.length + page.deletes.length;
      return respond(200, { ...page, throughSeq });
    },
  );
}

export function computerPage(
  devices: RemoteDeviceWireItem[],
  reset: boolean,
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
      live.shared.push(device);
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
