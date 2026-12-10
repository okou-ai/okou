import {
  chatThreadDraftArtifactTransforms,
  threadComposerDraftArtifactTransforms,
  composerDraftArtifactTransforms,
} from "./artifact-mention-drafts";
import {
  feedListArtifactTransforms,
  feedSummaryArtifactTransforms,
  feedConsumeArtifactTransforms,
} from "./artifact-mentions";
import { chatThreadDetailTransforms } from "./chat-thread-detail";
import {
  imageModelPreferenceTransforms,
  modelListImagePreferenceTransforms,
} from "./image-model-preference";
import {
  mailDraftBatchGetIosTransforms,
  mailDraftGetIosTransforms,
  mailDraftSendIosTransforms,
} from "./mail-draft-queued";
import type { ClientResponseTransform } from "./types";

// Complete compatibility inventory for build-time checks. Runtime routes import
// their own transforms directly and never load this aggregate registry.
export const iosResponseTransforms: readonly ClientResponseTransform[] = [
  ...imageModelPreferenceTransforms,
  ...modelListImagePreferenceTransforms,
  ...chatThreadDetailTransforms,
  ...chatThreadDraftArtifactTransforms,
  ...threadComposerDraftArtifactTransforms,
  ...composerDraftArtifactTransforms,
  ...feedListArtifactTransforms,
  ...feedSummaryArtifactTransforms,
  ...feedConsumeArtifactTransforms,
  ...mailDraftGetIosTransforms,
  ...mailDraftSendIosTransforms,
  ...mailDraftBatchGetIosTransforms,
].filter((entry) => {
  return entry.client === "ios";
});
