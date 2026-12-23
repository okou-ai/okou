import type { ChatThreadFollowup } from "@okouai/api-contracts/contracts/chat-thread-followup";

type RecommendedFollowupGenerationType = NonNullable<
  ChatThreadFollowup["generationType"]
>;

const FOLLOWUP_PROMPT_MAX_LENGTH = 2000;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function sanitizeFollowupPrompt(raw: string): string | null {
  const text = raw
    .replace(/^\s*(?:[-*]|\d+[.)])\s+/, "")
    .replace(/^["'“”‘’]+|["'“”‘’]+$/g, "")
    .trim();
  if (text.length === 0 || text.length > FOLLOWUP_PROMPT_MAX_LENGTH) {
    return null;
  }
  return text;
}

function isRecommendedFollowupGenerationType(
  value: unknown,
): value is RecommendedFollowupGenerationType {
  return value === "image" || value === "presentation" || value === "website";
}

function isJsonSyntaxPromptFragment(prompt: string): boolean {
  let fieldStart = 0;
  let onlyJsonPunctuation = true;
  for (let index = 0; index < prompt.length; index += 1) {
    const char = prompt.charAt(index);
    if (
      char !== "[" &&
      char !== "]" &&
      char !== "{" &&
      char !== "}" &&
      char !== "," &&
      char.trim() !== ""
    ) {
      onlyJsonPunctuation = false;
      fieldStart = index;
      break;
    }
  }
  if (onlyJsonPunctuation) {
    return true;
  }

  return /^"?(?:prompt|kind|generationType)"\s*:/.test(
    prompt.slice(fieldStart),
  );
}

function normalizeFollowupItem(item: unknown): ChatThreadFollowup | null {
  if (!isRecord(item) || typeof item.prompt !== "string") {
    return null;
  }
  if (
    item.kind !== "talk" &&
    item.kind !== "generate" &&
    item.kind !== "workflow" &&
    item.kind !== "email"
  ) {
    return null;
  }
  const prompt = sanitizeFollowupPrompt(item.prompt);
  if (prompt === null || isJsonSyntaxPromptFragment(prompt)) {
    return null;
  }
  return {
    prompt,
    kind: item.kind,
    ...(item.kind === "generate" &&
    isRecommendedFollowupGenerationType(item.generationType)
      ? { generationType: item.generationType }
      : {}),
  };
}

export type RecommendedFollowupOutcome =
  | { readonly kind: "followup"; readonly followup: ChatThreadFollowup }
  | { readonly kind: "none" }
  | { readonly kind: "unavailable" };

/**
 * Follow-up output allows an explicit `{"kind":"none"}` suppression result
 * distinct from an unparseable/unavailable provider response.
 */
export function normalizeRecommendedFollowup(
  value: unknown,
  presentationSlideLimit: number | null,
): RecommendedFollowupOutcome {
  if (isRecord(value) && value.kind === "none") {
    return { kind: "none" };
  }
  // Do not expose model-only slide counts in the stored or public follow-up.
  if (
    presentationSlideLimit !== null &&
    isRecord(value) &&
    value.generationType === "presentation"
  ) {
    const slides = value.presentationSlides;
    if (
      typeof slides !== "number" ||
      !Number.isInteger(slides) ||
      slides < 0 ||
      slides > presentationSlideLimit
    ) {
      return { kind: "none" };
    }
  }
  const followup = normalizeFollowupItem(value);
  return followup === null
    ? { kind: "unavailable" }
    : { kind: "followup", followup };
}
