import { chatThreadDraftContract } from "../contracts/chat-threads";
import { composerDraftContract } from "../contracts/composer-draft";
import {
  nativeArtifactTransforms,
  projectArtifactDraft,
} from "./artifact-mention-transforms";

export const chatThreadDraftArtifactTransforms = nativeArtifactTransforms(
  chatThreadDraftContract.get,
  (body) => {
    return projectArtifactDraft(
      chatThreadDraftContract.get.responses[200].parse(body),
    );
  },
);

// Builds with the same marketing version can have different editors. Keep
// projecting for older readers until #53163 retires the compatibility path.
// This opt-in does not apply to legacy drafts or signed feed suggestions.
const structuredArtifacts = { header: "X-Okou-Draft-Artifacts", value: "1" };

export const threadComposerDraftArtifactTransforms = nativeArtifactTransforms(
  chatThreadDraftContract.readComposer,
  (body) => {
    return projectArtifactDraft(
      chatThreadDraftContract.readComposer.responses[200].parse(body),
    );
  },
  structuredArtifacts,
);

export const composerDraftArtifactTransforms = nativeArtifactTransforms(
  composerDraftContract.get,
  (body) => {
    return projectArtifactDraft(
      composerDraftContract.get.responses[200].parse(body),
    );
  },
  structuredArtifacts,
);
