import { openRouterKey$ } from "./openrouter-key";
import { object, string } from "zod";
import { createHash } from "node:crypto";
import { v5 as uuidv5 } from "uuid";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import { voiceTranscriptions } from "@okouai/db/schema/voice-transcription";
import { VOICE_TRANSCRIPTION_MODEL } from "@okouai/api-contracts/contracts/voice-clips";
import {
  conflict,
  insufficientCredits,
  notConfigured,
  providerUnavailable,
} from "../../lib/error";
import { now, nowDate } from "../../lib/time";
import { settle } from "../utils";
import type { VoiceContentPart } from "../external/voice-completion-types";
import { writeDb$ } from "../external/db";
import {
  generateOpenRouterVoice,
  OpenRouterVoiceError,
  VOICE_INPUT_MODEL,
} from "../external/openrouter-voice";
import { voiceTranscriptionUsage } from "./voice-transcription-usage";
import {
  TRANSCRIPTION_TIMEOUT_MS,
  clipBudgetSeconds,
  transcriptionLimits,
} from "./voice-transcription-limits";
import { loadVoiceClipBytes$, resolveVoiceClips$ } from "./voice-clips.service";
import { checkBillableOperationCredits$ } from "./billable-operation-admission.service";
import { recordProviderUsageBatch$ } from "./provider-usage-publication.service";
import { RAW_USAGE_RETENTION_DAYS } from "./credit-usage-batch";
import { processUsageEventKeys$ } from "./credit-usage.service";

const transcriptOutput = object({ transcript: string() });
const TRANSCRIPTION_NAMESPACE = "1db7b130-7dbd-41a7-a756-f211f179dceb";
const categories = {
  audioTokens: "tokens.input.audio",
  textTokens: "tokens.input.text",
  cachedAudioTokens: "tokens.input.cached_audio",
  cachedTextTokens: "tokens.input.cached_text",
  outputTokens: "tokens.output",
} as const;
type Receipt = typeof voiceTranscriptions.$inferSelect;

const deliverTranscript$ = command(
  async ({ set }, receipt: Receipt, signal: AbortSignal) => {
    if (receipt.transcript === null) {
      return conflict(
        "Transcription is pending or its provider outcome is unknown",
      );
    }
    if (receipt.settledAt === null) {
      // A debit can commit before the receipt is marked settled. After raw
      // usage compaction we cannot distinguish that case from a missing debit.
      // Reserve a full request lifetime before the earliest possible removal.
      const earliestRemoval =
        receipt.createdAt.getTime() + RAW_USAGE_RETENTION_DAYS * 86_400_000;
      if (now() + TRANSCRIPTION_TIMEOUT_MS >= earliestRemoval) {
        return conflict("Transcription billing requires reconciliation");
      }
      const events = Object.entries(categories).flatMap(([key, category]) => {
        const quantity = receipt[key as keyof typeof categories];
        if (quantity === null) {
          throw new Error("Incomplete transcription usage checkpoint");
        }
        return quantity > 0
          ? [
              {
                idempotencyKey: uuidv5(category, receipt.id),
                kind: "model",
                provider: VOICE_TRANSCRIPTION_MODEL,
                category,
                quantity,
              },
            ]
          : [];
      });
      await set(
        recordProviderUsageBatch$,
        {
          orgId: receipt.orgId,
          userId: receipt.userId,
          runId: receipt.runId ?? undefined,
          events,
        },
        signal,
      );
      await set(
        processUsageEventKeys$,
        {
          orgId: receipt.orgId,
          idempotencyKeys: events.map((e) => {
            return e.idempotencyKey;
          }),
        },
        signal,
      );
      await set(writeDb$)
        .update(voiceTranscriptions)
        .set({ settledAt: nowDate() })
        .where(eq(voiceTranscriptions.id, receipt.id));
    }
    return { status: 200 as const, body: { transcript: receipt.transcript } };
  },
);

const completeVoiceTranscription$ = command(
  async (
    { set },
    key: string,
    claim: Pick<
      typeof voiceTranscriptions.$inferInsert,
      "id" | "userId" | "orgId" | "runId" | "requestHash"
    >,
    recording: { content: readonly VoiceContentPart[]; seconds: number },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const claimed = await db
      .insert(voiceTranscriptions)
      .values(claim)
      .onConflictDoNothing();
    signal.throwIfAborted();
    if (!(claimed.rowCount ?? 0)) {
      return conflict(
        "Transcription already claimed; retry the same operation",
      );
    }
    const limits = transcriptionLimits(recording.seconds);
    const generated = await settle(
      generateOpenRouterVoice(
        key,
        {
          // VOICE_TRANSCRIPTION_MODEL remains the public command and pricing key.
          model: VOICE_INPUT_MODEL,
          content: recording.content,
          systemPrompt:
            "Faithfully transcribe these audio clips in order in their original languages. Return the speech as text. For silence return an empty transcript.",
          jsonSchema: {
            name: "ordered_voice_transcript",
            properties: { transcript: {} },
            required: ["transcript"],
          },
          maxOutputTokens: limits.maxOutputTokens,
          timeoutMs: limits.timeoutMs,
        },
        (text, usage) => {
          const { transcript } = transcriptOutput.parse(JSON.parse(text));
          const counts = voiceTranscriptionUsage(usage);
          if (
            counts.outputTokens > limits.maxOutputTokens ||
            transcript.length > limits.maxTranscriptCharacters
          ) {
            throw new Error("Transcription exceeded the recording budget");
          }
          return { transcript, ...counts };
        },
        signal,
      ),
      signal,
    );
    if (!generated.ok) {
      if (
        generated.error instanceof OpenRouterVoiceError &&
        generated.error.reason === "http" &&
        generated.error.status === 429
      ) {
        // OpenRouter rejected this attempt before generation. A retry can claim it.
        await db
          .delete(voiceTranscriptions)
          .where(eq(voiceTranscriptions.id, claim.id));
        signal.throwIfAborted();
        return providerUnavailable(
          "OpenRouter rate limited transcription. Retry the same operation.",
        );
      }
      return providerUnavailable(
        "Transcription did not produce a complete result. The operation has been retained for reconciliation.",
      );
    }
    const result = generated.value;
    const [receipt] = await db
      .update(voiceTranscriptions)
      .set(result)
      .where(eq(voiceTranscriptions.id, claim.id))
      .returning();
    signal.throwIfAborted();
    if (!receipt) {
      throw new Error("Missing transcription checkpoint");
    }
    return await set(deliverTranscript$, receipt, signal);
  },
);

export const transcribeClips$ = command(
  async (
    { get, set },
    args: {
      userId: string;
      orgId: string;
      runId?: string;
      model: typeof VOICE_TRANSCRIPTION_MODEL;
      fileIds: string[];
      operationId?: string;
    },
    signal: AbortSignal,
  ) => {
    const resolved = await set(resolveVoiceClips$, args, signal);
    if ("status" in resolved) {
      return resolved;
    }
    const db = set(writeDb$);
    const hash = createHash("sha256")
      .update(
        JSON.stringify([
          args.model,
          ...args.fileIds.map((id) => {
            return id.toLowerCase();
          }),
        ]),
      )
      .digest("hex");
    const id = uuidv5(
      JSON.stringify([
        args.orgId,
        args.userId,
        args.runId ?? null,
        args.operationId ?? hash,
      ]),
      TRANSCRIPTION_NAMESPACE,
    );
    const [existing] = await db
      .select()
      .from(voiceTranscriptions)
      .where(eq(voiceTranscriptions.id, id));
    signal.throwIfAborted();
    if (existing) {
      return existing.requestHash === hash
        ? await set(deliverTranscript$, existing, signal)
        : conflict("Operation ID belongs to another input");
    }
    const credit = await set(checkBillableOperationCredits$, args, signal);
    if (!credit) {
      return insufficientCredits();
    }
    const key = await get(openRouterKey$);
    signal.throwIfAborted();
    if (!key) {
      return notConfigured("Voice transcription is not configured");
    }
    const prices = await db
      .select()
      .from(usagePricing)
      .where(
        and(
          eq(usagePricing.kind, "model"),
          eq(usagePricing.provider, args.model),
        ),
      );
    signal.throwIfAborted();
    if (
      !Object.values(categories).every((category) => {
        return prices.some((p) => {
          return p.category === category && p.unitSize > 0 && p.unitPrice > 0;
        });
      })
    ) {
      return notConfigured("Voice transcription pricing is incomplete");
    }

    const content: VoiceContentPart[] = [];
    let seconds = 0;
    for (const clip of resolved.clips) {
      const bytes = await set(loadVoiceClipBytes$, clip, signal);
      seconds += await clipBudgetSeconds(bytes, clip.mimeType);
      signal.throwIfAborted();
      content.push({
        type: "audio",
        audio: { data: bytes.toString("base64"), mimeType: clip.mimeType },
      });
    }
    // Acknowledge only after the receipt. An interrupted provider attempt
    // leaves its claim in place for reconciliation, never automatic replay.
    return await set(
      completeVoiceTranscription$,
      key,
      {
        id,
        orgId: args.orgId,
        userId: args.userId,
        runId: args.runId,
        requestHash: hash,
      },
      { content, seconds },
      AbortSignal.timeout(TRANSCRIPTION_TIMEOUT_MS),
    );
  },
);
