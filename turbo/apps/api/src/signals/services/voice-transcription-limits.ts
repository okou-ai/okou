import { parseBuffer } from "music-metadata";
import { OPENROUTER_VOICE_MAX_OUTPUT_TOKENS } from "../external/openrouter-voice";
import { tapError } from "../utils";

export const TRANSCRIPTION_TIMEOUT_MS = 240_000;

// Some streaming containers omit duration. Reserve room even for low-bitrate
// Opus (about 460 bytes/s for silent WebM), without assuming PCM or granting
// the model ceiling for a tiny clip. This estimate is never used for billing.
const STREAM_BYTES_PER_SECOND = 384;

export async function clipBudgetSeconds(bytes: Uint8Array, mimeType: string) {
  const metadata = await tapError(
    parseBuffer(
      bytes,
      { mimeType, size: bytes.length },
      { duration: true, skipCovers: true },
    ),
  );
  const seconds = metadata?.format.duration;
  if (seconds === undefined || !Number.isFinite(seconds) || seconds <= 0) {
    return bytes.length / STREAM_BYTES_PER_SECOND;
  }
  // Duration headers are untrusted. Even highly compressed silence can fit
  // well below the streaming estimate, but a tiny header cannot grant hours.
  return Math.min(seconds, bytes.length / 64);
}

export function transcriptionLimits(seconds: number) {
  // One allowance for the JSON envelope and reasoning, then room for fast
  // multilingual speech. Bound decoded text independently of reported tokens.
  const duration = Math.ceil(seconds);
  return {
    maxOutputTokens: Math.min(
      OPENROUTER_VOICE_MAX_OUTPUT_TOKENS,
      512 + 32 * duration,
    ),
    maxTranscriptCharacters: 512 + 64 * duration,
    // Allow startup latency and longer recordings, leaving time to checkpoint.
    timeoutMs: Math.min(
      TRANSCRIPTION_TIMEOUT_MS - 10_000,
      30_000 + 200 * duration,
    ),
  };
}
