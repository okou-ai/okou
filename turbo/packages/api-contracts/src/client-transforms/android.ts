import type { ClientResponseTransform } from "./types";

// Complete compatibility inventory for build-time checks. Android is pre-launch
// (not released on a store), so contract changes raise
// android-client-compatibility.json instead of adding Android transforms.
export const androidResponseTransforms: readonly ClientResponseTransform[] = [];
