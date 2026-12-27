import { createHash } from "node:crypto";
import type { DurableObjectState, R2Bucket } from "@cloudflare/workers-types";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { now } from "./time";
import { opusPages, type OpusPosition } from "./voice-ogg";

interface Progress {
  position: OpusPosition;
  slot: number;
  digest: string;
  size: number;
  complete: boolean;
}

// Only the authenticated API can address a recording. R2 owns the bytes,
// the Durable Object serializes changes and remembers the last receipt.
export class VoiceUpload {
  constructor(
    private readonly ctx: DurableObjectState,
    private readonly env: { PRIVATE_ARTIFACTS_BUCKET: R2Bucket },
  ) {}

  private temporary(slot: number) {
    return "voice-staging/" + this.ctx.id.toString() + "/" + slot;
  }

  private async clean() {
    await this.env.PRIVATE_ARTIFACTS_BUCKET.delete([
      this.temporary(0),
      this.temporary(1),
    ]);
  }

  async alarm() {
    await this.ctx.blockConcurrencyWhile(async () => {
      await this.clean();
      await this.ctx.storage.deleteAll();
    });
  }

  private async combine(bytes: Buffer, previous?: Progress) {
    if (!previous) {
      return bytes;
    }
    const prefix = await this.env.PRIVATE_ARTIFACTS_BUCKET.get(
      this.temporary(previous.slot),
    );
    if (prefix?.size !== previous.size) {
      return null;
    }
    return Buffer.concat([Buffer.from(await prefix.arrayBuffer()), bytes]);
  }

  private async publish(key: string, bytes: Buffer, samples: number) {
    const bucket = this.env.PRIVATE_ARTIFACTS_BUCKET;
    const digest = createHash("sha256").update(bytes).digest("hex");
    const created = await bucket.put(key, bytes, {
      onlyIf: { etagDoesNotMatch: "*" },
      httpMetadata: { contentType: "audio/ogg" },
      customMetadata: {
        "artifact-id": key.split("/")[1]!,
        "voice-sha256": digest,
        "voice-samples": String(samples),
      },
    });
    if (created) {
      return true;
    }
    // Recover a PUT whose acknowledgement was lost before progress committed.
    const stored = await bucket.head(key);
    return stored?.customMetadata?.["voice-sha256"] === digest;
  }

  private async discard(previous?: Progress) {
    if (!previous?.complete) {
      await this.ctx.storage.setAlarm(now() + 60 * 60 * 1000);
      await this.ctx.storage.put("discarded", true);
    }
    await this.clean();
    return Response.json({ offset: 0 });
  }

  async fetch(request: Request): Promise<Response> {
    const patch = uploadsContract.voice.body.parse(await request.json());
    const key = new URL(request.url).pathname.slice(1);
    const storage = this.ctx.storage;
    const bucket = this.env.PRIVATE_ARTIFACTS_BUCKET;
    return this.ctx.blockConcurrencyWhile(async () => {
      const previous = await storage.get<Progress>("progress");
      if (patch.discard) {
        return this.discard(previous);
      }
      const digest = createHash("sha256")
        .update(JSON.stringify(patch))
        .digest("hex");
      const receipt = (progress: Progress) => {
        return Response.json({
          offset: progress.position.offset,
          ...(progress.complete ? { size: progress.size } : {}),
        });
      };
      // A lost HTTP response can be retried without appending twice.
      if (await storage.get("discarded")) {
        return new Response(null, { status: 409 });
      }
      if (previous?.digest === digest) {
        return receipt(previous);
      }
      if (previous?.complete) {
        return new Response(null, { status: 409 });
      }
      if (patch.offset !== (previous ? previous.position.offset : 0)) {
        return new Response(null, { status: 409 });
      }
      const addition = opusPages(patch, previous?.position);
      if (
        !addition ||
        (previous?.size ?? 0) + addition.bytes.length > 5 * 1024 * 1024
      ) {
        return new Response(null, { status: 400 });
      }
      const bytes = await this.combine(addition.bytes, previous);
      if (!bytes) {
        return new Response(null, { status: 409 });
      }
      const next: Progress = {
        position: addition.position,
        slot: Math.floor(patch.offset / 250) % 2,
        digest,
        size: bytes.length,
        complete: patch.samples !== undefined,
      };
      // Arm cleanup before the first R2 write. Alternating keys keeps the last
      // acknowledged prefix intact if the next write is interrupted.
      await storage.setAlarm(now() + 60 * 60 * 1000);
      if (patch.samples !== undefined) {
        if (!(await this.publish(key, bytes, patch.samples))) {
          return new Response(null, { status: 409 });
        }
      } else {
        await bucket.put(this.temporary(next.slot), bytes);
      }
      await storage.put("progress", next);
      if (next.complete) {
        await this.clean();
      }
      return receipt(next);
    });
  }
}
