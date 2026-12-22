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

// Installed iOS readers cannot decode artifact parts, even when another client
// authored them. Keep maxVersion unbounded until a supporting build is
// published. Remove these entries, route mounts and tests only after the
// enforced iOS minimum excludes the last incompatible reader. Follow-up: #53163.
export function nativeArtifactTransforms(
  route: AppRoute,
  transform: ClientResponseTransform["transform"],
  readerCapability?: ClientResponseTransform["readerCapability"],
): readonly ClientResponseTransform[] {
  return [
    {
      client: "ios",
      method: route.method,
      path: route.path,
      status: 200,
      maxVersion: null,
      ...(readerCapability && { readerCapability }),
      since: "#53066",
      transform,
    },
  ];
}
