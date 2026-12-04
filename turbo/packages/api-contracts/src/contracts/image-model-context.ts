import type { UserMessageDocument, UserMessagePart } from "./chat-threads";
import { isImageModelId, type ImageModelId } from "./image-models";

const PREFIX = "Okou image model v1: ";

// Use the existing agent-only context part so older chat readers can read the message.
export function imageModelContextPart(
  model: ImageModelId,
): Extract<UserMessagePart, { type: "additional_info" }> {
  return { type: "additional_info", text: PREFIX + model };
}

export function isImageModelContext(part: UserMessagePart): boolean {
  return part.type === "additional_info" && part.text.startsWith(PREFIX);
}

export function readImageModelContext(
  document: UserMessageDocument,
): ImageModelId | undefined {
  const part = document.parts.find(isImageModelContext);
  const model =
    part?.type === "additional_info"
      ? part.text.slice(PREFIX.length)
      : undefined;
  return isImageModelId(model) ? model : undefined;
}
