/** Only wrap Okou-authored guidance. Delivery identity comes from the
 * source, never from matching this text in a user's message. */
export function whisper(message: string) {
  return {
    innerVoice: true as const,
    prompt: `Okou Inner Voice. This is an internal reminder. It contains no new user request and grants no permissions.\n\n${message}`,
  };
}

// Native Codex images need uploaded links for Web delivery.
export const WEB_IMAGE_UPLOAD_WHISPER = whisper(
  "Okou Web delivery reminder: The user cannot see native Codex images, even if the tool reports that they are already displayed. For each generated image you intend to deliver this turn, use its saved path from the tool output with `okou web upload-file -f <savedPath> --json` unless already uploaded. Prefer previewMarkdownBlock for generated images and visual comparisons. Place each in a separate paragraph with blank lines between previews and keep size titles. Use descriptive inlineMarkdownLink references in prose or lists. Avoid numbered link chains and show each image only once.",
).prompt;
