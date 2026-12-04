import {
  chatThreadDraftArtifactTransforms,
  composerDraftArtifactTransforms,
} from "./artifact-mention-drafts";
import {
  feedListArtifactTransforms,
  feedSummaryArtifactTransforms,
  feedConsumeArtifactTransforms,
} from "./artifact-mentions";
import type { ClientResponseTransform } from "./types";

// Runtime routes mount their own transforms; this aggregate is the build-time inventory.
export const androidResponseTransforms: readonly ClientResponseTransform[] = [
  ...chatThreadDraftArtifactTransforms,
  ...composerDraftArtifactTransforms,
  ...feedListArtifactTransforms,
  ...feedSummaryArtifactTransforms,
  ...feedConsumeArtifactTransforms,
].filter((entry) => {
  return entry.client === "android";
});
