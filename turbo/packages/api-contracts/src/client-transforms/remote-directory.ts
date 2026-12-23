import { remoteDevicesContract } from "../contracts/remote-devices";
import type { ClientResponseTransform } from "./types";

const { list } = remoteDevicesContract;

// The pinned iOS reader only accepts the old directory. Retire this projection
// when the pin and both iOS floors exclude pre-#58877 readers (#58860).
export const remoteDirectoryTransforms: readonly ClientResponseTransform[] = [
  {
    client: "ios",
    method: list.method,
    path: list.path,
    status: 200,
    maxVersion: null,
    since: "#58861",
    transform(body) {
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
  },
];
