import { remoteDirectoryTransforms } from "./remote-directory";
import type { ClientResponseTransform } from "./types";

// Complete compatibility inventory for build-time checks. Runtime routes import
// their own transforms directly and never load this aggregate registry.
export const desktopResponseTransforms: readonly ClientResponseTransform[] =
  remoteDirectoryTransforms.filter((entry) => {
    return entry.client === "desktop";
  });
