import {
  computerUseHostCommandNextResponseSchema,
  computerUseSessionHostsContract,
} from "../contracts/computer-use";
import type { ClientResponseTransform } from "./types";

// Installed Desktop builds prior to the `directories.list` capability release
// declare the previous `command.kind` enum in the production contract baseline
// and never advertise `directories.list` in `supportedCapabilities`, so they
// cannot claim it at runtime. Keep the 200 claim shape strictly within the
// pre-directory-listing contract for those builds until the enforced floor
// excludes them.
export const desktopDirectoryCommandTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "desktop",
      method: computerUseSessionHostsContract.next.method,
      path: computerUseSessionHostsContract.next.path,
      status: 200,
      maxVersion: null,
      since: "workspace-folder-browser",
      transform: (body) => {
        const parsed = computerUseHostCommandNextResponseSchema.parse(body);
        if (
          parsed.status === "command" &&
          parsed.command.kind === "directories.list"
        ) {
          return { status: "idle" as const };
        }
        return parsed;
      },
    },
  ];
