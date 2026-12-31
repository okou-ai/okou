import { MAX_TOTAL_AUDIO_BYTES } from "@okouai/api-contracts/contracts/voice-clips";
import { openDB, type DBSchema } from "idb";
import { observeClientOperation } from "../../lib/client-telemetry.ts";
import { encodeVoiceDraftPcmWav } from "../voice-io/voice-draft-pcm.ts";
import { runIndexedDbTransaction } from "./indexeddb-client.ts";

// Each mono PCM WAV has a 44-byte header and two bytes per sample.
export const MAX_WAV_SAMPLES = (MAX_TOTAL_AUDIO_BYTES - 44) / 2;

export interface VoiceDraftRecordingRecord {
  readonly id: string;
  readonly sampleCount: number;
  readonly chunkCount: number;
}

interface VoiceDraftRecordingDatabase extends DBSchema {
  readonly drafts: {
    readonly key: string;
    readonly value: VoiceDraftRecordingRecord;
  };
  readonly chunks: {
    readonly key: [string, string, number];
    readonly value: ArrayBuffer;
  };
}

async function openVoiceDraftRecordingDatabase() {
  return await observeClientOperation(
    { event_name: "indexeddb.open", database: "voice_drafts" },
    async () => {
      const database = await openDB<VoiceDraftRecordingDatabase>(
        "okou-voice-drafts",
        2,
        {
          upgrade(database, oldVersion) {
            // Version 1 used an incompatible recording format.
            if (oldVersion > 0) {
              database.deleteObjectStore("drafts");
              database.deleteObjectStore("chunks");
            }
            database.createObjectStore("drafts");
            database.createObjectStore("chunks");
          },
        },
      );
      database.addEventListener("versionchange", () => {
        database.close();
      });
      return database;
    },
  );
}

function chunkRange(key: string, id: string): IDBKeyRange {
  return IDBKeyRange.bound([key, id, 0], [key, id, Number.MAX_SAFE_INTEGER]);
}

export async function readVoiceDraftRecording(
  key: string,
): Promise<VoiceDraftRecordingRecord | null> {
  const database = await openVoiceDraftRecordingDatabase();
  const recording = await runIndexedDbTransaction(
    {
      database: "voice_drafts",
      template: "voice_drafts.get",
      transaction_mode: "readonly",
    },
    () => {
      return database.transaction("drafts", "readonly");
    },
    async (transaction, track) => {
      return (await track(transaction.store.get(key))) ?? null;
    },
  );
  database.close();
  return recording;
}

/** Preserve an unfinished recording when a composer resumes. */
export async function createVoiceDraftRecording(
  key: string,
  id: string,
): Promise<VoiceDraftRecordingRecord> {
  const database = await openVoiceDraftRecordingDatabase();
  const recording = await runIndexedDbTransaction(
    {
      database: "voice_drafts",
      template: "voice_drafts.create",
      transaction_mode: "readwrite",
    },
    () => {
      return database.transaction("drafts", "readwrite");
    },
    async (transaction, track) => {
      const existing = await track(transaction.store.get(key));
      if (existing?.sampleCount) {
        return existing;
      }
      const recording = {
        id,
        sampleCount: 0,
        chunkCount: 0,
      };
      await track(transaction.store.put(recording, key));
      return recording;
    },
  );
  database.close();
  return recording;
}

/** Append one PCM chunk and return the recording as stored afterwards. */
export async function appendVoiceDraftSamples(
  key: string,
  id: string,
  sequence: number,
  samples: Float32Array,
  sampleLimit: number,
) {
  const database = await openVoiceDraftRecordingDatabase();
  const appended = await runIndexedDbTransaction(
    {
      database: "voice_drafts",
      template: "voice_drafts.append",
      transaction_mode: "readwrite",
    },
    () => {
      return database.transaction(["drafts", "chunks"], "readwrite");
    },
    async (transaction, track) => {
      const drafts = transaction.objectStore("drafts");
      const recording = await track(drafts.get(key));
      if (recording?.id !== id || recording.chunkCount !== sequence) {
        throw new Error("Voice recording ownership or chunk sequence changed");
      }
      const remaining = sampleLimit - recording.sampleCount;
      const batch = samples.slice(0, remaining);
      await track(
        transaction
          .objectStore("chunks")
          .add(batch.buffer, [key, id, sequence]),
      );
      const appended = {
        ...recording,
        chunkCount: sequence + 1,
        sampleCount: recording.sampleCount + batch.length,
      };
      await track(drafts.put(appended, key));
      return { recording: appended, batch };
    },
  );
  database.close();
  return appended;
}

// Page reads so that a slow connection or a restored draft never requires
// fetching the entire recording into memory to resume encoding.
export async function readVoiceDraftChunks(
  key: string,
  id: string,
  first: number,
  end: number,
): Promise<ArrayBuffer[]> {
  const database = await openVoiceDraftRecordingDatabase();
  using _connection = {
    [Symbol.dispose]: () => {
      return database.close();
    },
  };
  return await runIndexedDbTransaction(
    {
      database: "voice_drafts",
      template: "voice_drafts.audio",
      transaction_mode: "readonly",
    },
    () => {
      return database.transaction("chunks", "readonly");
    },
    async (transaction, track) => {
      const last = Math.min(first + 32, end) - 1;
      const chunks = await track(
        transaction.store.getAll(
          IDBKeyRange.bound([key, id, first], [key, id, last]),
        ),
      );
      if (chunks.length !== last - first + 1) {
        throw new Error("Voice recording has missing audio");
      }
      return chunks;
    },
  );
}

export async function readVoiceDraftAudio(
  key: string,
  recording: VoiceDraftRecordingRecord,
  signal: AbortSignal,
): Promise<Blob> {
  if (recording.sampleCount > MAX_WAV_SAMPLES) {
    throw new Error("The full recording requires Opus upload");
  }
  const samples = new Float32Array(recording.sampleCount);
  let offset = 0;
  let first = 0;
  while (first < recording.chunkCount) {
    const chunks = await readVoiceDraftChunks(
      key,
      recording.id,
      first,
      recording.chunkCount,
    );
    signal.throwIfAborted();
    for (const chunk of chunks) {
      const batch = new Float32Array(chunk);
      samples.set(batch, offset);
      offset += batch.length;
    }
    first += chunks.length;
  }
  return encodeVoiceDraftPcmWav(samples);
}

export async function deleteVoiceDraftRecording(
  key: string,
  id: string,
): Promise<void> {
  const database = await openVoiceDraftRecordingDatabase();
  await runIndexedDbTransaction(
    {
      database: "voice_drafts",
      template: "voice_drafts.delete",
      transaction_mode: "readwrite",
    },
    () => {
      return database.transaction(["drafts", "chunks"], "readwrite");
    },
    async (transaction, track) => {
      const drafts = transaction.objectStore("drafts");
      const current = await track(drafts.get(key));
      if (current?.id === id) {
        await track(
          transaction.objectStore("chunks").delete(chunkRange(key, id)),
        );
        await track(drafts.delete(key));
      }
    },
  );
  database.close();
}
