import { enum as zEnum } from "zod";

export const MAX_TOTAL_AUDIO_BYTES = 25 * 1024 * 1024;
export const MAX_VOICE_CLIPS = 32;
export const VOICE_TRANSCRIPTION_MODEL = "google/gemini-3.1-flash-lite";

export const deviceVoiceContentTypes = ["audio/wav", "audio/flac"] as const;
export const deviceVoiceContentTypeSchema = zEnum(deviceVoiceContentTypes);
