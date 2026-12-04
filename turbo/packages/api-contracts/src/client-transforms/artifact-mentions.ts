import { feedContract, type Suggestion } from "../contracts/feed";
import {
  nativeArtifactTransforms,
  projectArtifactDraft,
} from "./artifact-mention-transforms";

export function projectArtifactSuggestion<T extends Suggestion>(item: T): T {
  return {
    ...item,
    content: {
      ...item.content,
      options: item.content.options.map((option) => {
        return { ...option, draft: projectArtifactDraft(option.draft) };
      }),
      customOption: {
        ...item.content.customOption,
        draft: projectArtifactDraft(item.content.customOption.draft),
      },
    },
  };
}

export const feedListArtifactTransforms = nativeArtifactTransforms(
  feedContract.list,
  (body) => {
    const page = feedContract.list.responses[200].parse(body);
    return {
      ...page,
      items: page.items.map((item) => {
        return item.type === "suggestion"
          ? projectArtifactSuggestion(item)
          : item;
      }),
    };
  },
);

export const feedSummaryArtifactTransforms = nativeArtifactTransforms(
  feedContract.summary,
  (body) => {
    const summary = feedContract.summary.responses[200].parse(body);
    const first = summary.firstItem;
    return first?.type === "suggestion"
      ? { ...summary, firstItem: projectArtifactSuggestion(first) }
      : summary;
  },
);

export const feedConsumeArtifactTransforms = nativeArtifactTransforms(
  feedContract.consume,
  (body) => {
    return projectArtifactSuggestion(
      feedContract.consume.responses[200].parse(body),
    );
  },
);
