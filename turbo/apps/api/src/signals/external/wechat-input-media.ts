import { fileTypeFromBuffer } from "file-type/core";
import { inferMimetype } from "../../lib/mimetype";
import type { WechatMessage } from "@okouai/api-contracts/contracts/wechat-protocol";
import {
  downloadWechatMediaStream,
  WechatMediaDownloadError,
} from "./wechat-media";
import { settle, startUntrackedBestEffortCleanup } from "../utils";

// file-type's recommended probe size. The first decrypted chunk can be
// smaller than the signature, and a TransformStream need not support BYOB.
const IMAGE_SAMPLE_BYTES = 4100;

async function identifyImage(
  body: ReadableStream<Uint8Array>,
  signal: AbortSignal,
): Promise<Response> {
  const reader = body.getReader();
  const sample = new Uint8Array(IMAGE_SAMPLE_BYTES);
  let used = 0;
  let rest: Uint8Array | undefined;
  while (used < sample.length) {
    const chunk = await reader.read();
    signal.throwIfAborted();
    if (chunk.done) {
      break;
    }
    const take = Math.min(chunk.value.length, sample.length - used);
    sample.set(chunk.value.subarray(0, take), used);
    used += take;
    if (take < chunk.value.length) {
      rest = chunk.value.subarray(take);
    }
  }
  reader.releaseLock();
  const header = sample.subarray(0, used);
  const detected = await settle(fileTypeFromBuffer(header), signal);
  if (!detected.ok || !detected.value?.mime.startsWith("image/")) {
    startUntrackedBestEffortCleanup(body.cancel());
    throw new WechatMediaDownloadError(
      "invalid-media",
      "WeChat image format is not supported",
    );
  }
  const replay = body.pipeThrough(
    new TransformStream<Uint8Array, Uint8Array>({
      start(controller) {
        controller.enqueue(header);
        if (rest) {
          controller.enqueue(rest);
        }
      },
    }),
    { signal },
  );
  return new Response(replay, {
    headers: { "Content-Type": detected.value.mime },
  });
}

/** Tencent image items have no filename or MIME type; inspect decrypted bytes. */
export async function downloadWechatInputMedia(
  item: NonNullable<WechatMessage["item_list"]>[number],
  signal: AbortSignal,
): Promise<Response> {
  const body = await downloadWechatMediaStream(item, signal);
  signal.throwIfAborted();
  if (item.type === 2) {
    return await identifyImage(body, signal);
  }
  const contentType =
    item.type === 5
      ? "video/mp4"
      : inferMimetype(item.file_item?.file_name ?? "");
  // Keep the plaintext length unknown until final padding and size checks pass.
  return new Response(body, { headers: { "Content-Type": contentType } });
}
