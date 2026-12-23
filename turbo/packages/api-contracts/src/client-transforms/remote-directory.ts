import { remoteDevicesContract } from "../contracts/remote-devices";
import type { ClientResponseTransform } from "./types";

const { list } = remoteDevicesContract;

// Installed iOS readers reject standalone and android. Desktop also requires
// the SSH array. Only project connections already visible to this caller.
const directory = {
  method: list.method,
  path: list.path,
  status: 200,
  since: "#58861",
  transform(body: unknown) {
    const { devices } = list.responses[200].parse(body);
    return {
      devices: devices.map((device) => {
        return {
          ...device,
          connections: device.connections.map(({ kind, ...connection }) => {
            return {
              ...connection,
              kind: "desktop",
              hostKind: kind,
              sshDependencyIds: [],
            };
          }),
        };
      }),
    };
  },
};

// The gate covers published Desktop and has no verified App Store cutoff.
// Retire each projection once its floors exclude pre-#58877 readers (#58860).
export const remoteDirectoryTransforms: readonly ClientResponseTransform[] = [
  { ...directory, client: "desktop", maxVersion: "1.50.2" },
  { ...directory, client: "ios", maxVersion: null },
];
