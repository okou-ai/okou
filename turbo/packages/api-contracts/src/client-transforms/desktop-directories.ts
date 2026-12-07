import {
  computerUseHostCommandNextResponseSchema,
  computerUseSessionHostsContract,
} from "../contracts/computer-use";
import type { ClientResponseTransform } from "./types";

// Installed Desktop builds <= 0.59.0 declare the previous `command.kind` enum
// in the production contract baseline and never advertise `directories.list` in
// `supportedCapabilities`, so they cannot claim it at runtime.
// Surface: old Desktop (<= 0.59.0) -> new API.
// Remove this guard, its route mount, and its test once `minimumSupportedVersion`
// in `turbo/apps/api/src/lib/desktop-compatibility.json` exceeds `0.59.0`.
export const desktopDirectoryCommandTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "desktop",
      method: computerUseSessionHostsContract.next.method,
      path: computerUseSessionHostsContract.next.path,
      status: 200,
      maxVersion: "0.59.0",
      since: "#54850",
      transform: (body) => {
        const parsed = computerUseHostCommandNextResponseSchema.parse(body);
        if (
          parsed.status === "command" &&
          parsed.command.kind === "directories.list"
        ) {
          throw new Error(
            "Directory listing claims require a Desktop build with directories.list support",
          );
        }
        return parsed;
      },
    },
  ];
