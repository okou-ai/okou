import { channel } from "node:diagnostics_channel";
import { currentRequestRuntime } from "../../lib/request-runtime";

export const VIDEO_POSTER_CHANNEL = "okou.video.poster.v1";

// Media Transformations accepts inputs under 100 MB. The binding determines
// codec and duration support. No video bytes or signed URLs enter the trace.
export function canExtractPoster(contentType: string | null, size: number) {
  return contentType?.startsWith("video/") && size > 0 && size < 100_000_000;
}

export function publishVideoUpload(
  id: string,
  contentType: string | null,
  size: number,
) {
  if (canExtractPoster(contentType, size)) {
    channel(VIDEO_POSTER_CHANNEL).publish(id);
  }
}

export async function extractVideoPoster(body: ReadableStream<Uint8Array>) {
  const media = currentRequestRuntime()?.storage.MEDIA;
  if (!media) {
    await body.cancel();
    throw new Error("Missing Media binding for video posters");
  }
  const frame = await media
    .input(body)
    .transform({ width: 640 })
    .output({ mode: "frame", time: "1s", format: "jpg" })
    .response();
  if (!frame.ok || frame.headers.get("content-type") !== "image/jpeg") {
    throw new Error("Video frame extraction failed");
  }
  const jpeg = Buffer.from(await frame.arrayBuffer());
  if (jpeg[0] !== 0xff || jpeg[1] !== 0xd8 || jpeg[2] !== 0xff) {
    throw new Error("Invalid video poster");
  }
  return jpeg;
}
