import {
  chatThreadDraftContract,
  type ComposerDraft,
  type UserMessageInputPart,
} from "../contracts/chat-threads";
import { composerDraftContract } from "../contracts/composer-draft";
import { feedContract, type Suggestion } from "../contracts/feed";
import type { AppRoute } from "../contracts/trpc-contract";
import type { ClientResponseTransform } from "./types";

function projectArtifactDraft<T extends ComposerDraft>(draft: T): T {
  const message = draft.draftUserMessage;
  return {
    ...draft,
    draftUserMessage:
      message === null
        ? null
        : {
            ...message,
            parts: message.parts.map((part): UserMessageInputPart => {
              if (part.type === "artifact") {
                return {
                  type: "text",
                  text: `[Artifact: ${part.titleSnapshot}]`,
                };
              }
              if (part.type !== "feedback") {
                return part;
              }
              return {
                ...part,
                note: part.note.map((note) => {
                  return note.type === "artifact"
                    ? {
                        type: "text" as const,
                        text: `[Artifact: ${note.titleSnapshot}]`,
                      }
                    : note;
                }),
              };
            }),
          },
  };
}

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

// Installed native readers cannot decode artifact parts, even when another
// client authored them. Keep maxVersion unbounded until supporting builds are
// published. Remove each client's entries, route mounts and tests only after
// its enforced minimum excludes the last incompatible reader. Follow-up: #53163.
function nativeArtifactTransforms(
  route: AppRoute,
  transform: ClientResponseTransform["transform"],
  clients: readonly ClientResponseTransform["client"][] = ["ios", "android"],
): readonly ClientResponseTransform[] {
  return clients.map((client) => {
    return {
      client,
      method: route.method,
      path: route.path,
      status: 200,
      maxVersion: null,
      since: "#53066",
      transform,
    };
  });
}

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
