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

export const threadComposerDraftArtifactTransforms = nativeArtifactTransforms(
  chatThreadDraftContract.readComposer,
  (body) => {
    return projectArtifactDraft(
      chatThreadDraftContract.readComposer.responses[200].parse(body),
    );
  },
  ["ios"],
);

export const composerDraftArtifactTransforms = nativeArtifactTransforms(
  composerDraftContract.get,
  (body) => {
    return projectArtifactDraft(
      composerDraftContract.get.responses[200].parse(body),
    );
  },
);
