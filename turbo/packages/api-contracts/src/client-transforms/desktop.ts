import { desktopDirectoryCommandTransforms } from "./desktop-directories";
import type { ClientResponseTransform } from "./types";

// Complete compatibility inventory for build-time checks. Runtime routes import
// their own transforms directly and never load this aggregate registry.
export const desktopResponseTransforms: readonly ClientResponseTransform[] = [
  ...desktopDirectoryCommandTransforms,
];
