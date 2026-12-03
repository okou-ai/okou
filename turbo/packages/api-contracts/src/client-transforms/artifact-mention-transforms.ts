import type {
  ComposerDraft,
  UserMessageInputPart,
} from "../contracts/chat-threads";
import type { AppRoute } from "../contracts/trpc-contract";
import type { ClientResponseTransform } from "./types";

export function projectArtifactDraft<T extends ComposerDraft>(draft: T): T {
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

// Installed native readers cannot decode artifact parts, even when another
// client authored them. Keep maxVersion unbounded until supporting builds are
// published. Remove each client's entries, route mounts and tests only after
// its enforced minimum excludes the last incompatible reader. Follow-up: #53163.
export function nativeArtifactTransforms(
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
