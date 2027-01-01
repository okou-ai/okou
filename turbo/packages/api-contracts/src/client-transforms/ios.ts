import { projectDeviceTransforms } from "./device-workspace";
import {
  chatThreadDraftArtifactTransforms,
  threadComposerDraftArtifactTransforms,
  composerDraftArtifactTransforms,
} from "./artifact-mention-drafts";
import { feedConsumeArtifactTransforms } from "./artifact-mentions";
import {
  feedListIosTransforms,
  feedSummaryIosTransforms,
} from "./feed-credit-expiry";
import { chatThreadDetailTransforms } from "./chat-thread-detail";
import {
  connectorOauthStartIosTransforms,
  connectorOpenIdStartIosTransforms,
} from "./connector-oauth-start";
import { connectorSlugCallbackIosTransforms } from "./connector-slug-callback";
import {
  customConnectorGetPublicOAuthIosTransforms,
  customConnectorListPublicOAuthIosTransforms,
  customConnectorOAuthStartPublicOAuthIosTransforms,
  customConnectorValuesSetPublicOAuthIosTransforms,
} from "./custom-connector-public-oauth";
import {
  imageModelPreferenceTransforms,
  modelListImagePreferenceTransforms,
} from "./image-model-preference";
import {
  mailDraftBatchGetIosTransforms,
  mailDraftGetIosTransforms,
  mailDraftSendIosTransforms,
} from "./mail-draft-queued";
import { remoteDirectoryTransforms } from "./remote-directory";
import {
  workflowDetailIosTransforms,
  workflowListIosTransforms,
} from "./workflow-import-source";
import type { ClientResponseTransform } from "./types";

// Complete compatibility inventory for build-time checks. Runtime routes import
// their own transforms directly and never load this aggregate registry.
export const iosResponseTransforms: readonly ClientResponseTransform[] = [
  ...projectDeviceTransforms,
  ...remoteDirectoryTransforms,
  ...imageModelPreferenceTransforms,
  ...modelListImagePreferenceTransforms,
  ...chatThreadDetailTransforms,
  ...connectorOauthStartIosTransforms,
  ...connectorOpenIdStartIosTransforms,
  ...connectorSlugCallbackIosTransforms,
  ...customConnectorListPublicOAuthIosTransforms,
  ...customConnectorGetPublicOAuthIosTransforms,
  ...customConnectorOAuthStartPublicOAuthIosTransforms,
  ...customConnectorValuesSetPublicOAuthIosTransforms,
  ...chatThreadDraftArtifactTransforms,
  ...threadComposerDraftArtifactTransforms,
  ...composerDraftArtifactTransforms,
  ...feedListIosTransforms,
  ...feedSummaryIosTransforms,
  ...feedConsumeArtifactTransforms,
  ...mailDraftGetIosTransforms,
  ...mailDraftSendIosTransforms,
  ...mailDraftBatchGetIosTransforms,
  ...workflowListIosTransforms,
  ...workflowDetailIosTransforms,
].filter((entry) => {
  return entry.client === "ios";
});
