import { number, object } from "zod";

const count = number().int().nonnegative();
const usageSchema = object({
  prompt_tokens: count,
  completion_tokens: count,
  prompt_tokens_details: object({
    audio_tokens: count.positive(),
    cached_tokens: count.default(0),
  }),
});

export function voiceTranscriptionUsage(value: unknown) {
  const usage = usageSchema.parse(value);
  const { audio_tokens: audio, cached_tokens: cached } =
    usage.prompt_tokens_details;
  const text = usage.prompt_tokens - audio;
  // OpenRouter reports one cache total. Never guess the split across tariffs.
  if (
    text < 0 ||
    cached > usage.prompt_tokens ||
    (cached > 0 && cached < usage.prompt_tokens && text > 0)
  ) {
    throw new Error("Incomplete transcription input usage");
  }
  const cachedTextTokens = cached === usage.prompt_tokens ? text : 0;
  const cachedAudioTokens = cached - cachedTextTokens;
  return {
    textTokens: text - cachedTextTokens,
    audioTokens: audio - cachedAudioTokens,
    cachedTextTokens,
    cachedAudioTokens,
    // Reasoning is already included in completion_tokens.
    outputTokens: usage.completion_tokens,
  };
}
