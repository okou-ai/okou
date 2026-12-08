import { command } from "ccstate";
import type { ArtifactCheckboxSelection } from "../../lib/artifact-checkbox-context.ts";
import type {
  ComposerFeedbackSignals,
  FeedbackSource,
} from "./chat-feedback.ts";

/** Reuse removable quotes and their existing draft, submit and history format. */
export const addArtifactCheckboxContext$ = command(
  (
    { get, set },
    feedback: ComposerFeedbackSignals,
    source: Extract<FeedbackSource, { type: "artifact" }>,
    selection: ArtifactCheckboxSelection,
  ) => {
    const quote = `${selection.label}\n${JSON.stringify({
      ...selection,
      items: [...selection.items].sort((left, right) => {
        return left.id.localeCompare(right.id);
      }),
    })}`;
    const exists = get(feedback.items$).some((item) => {
      return (
        item.source?.type === "artifact" &&
        item.source.fileId === source.fileId &&
        item.source.artifactId === source.artifactId &&
        item.quote === quote
      );
    });
    if (!exists) {
      set(feedback.add$, { source, quote });
    }
  },
);
