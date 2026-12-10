export type DownloadProgress = (percent: number | null) => void;

/** Read decoded response bytes, preserving streaming and cancellation. */
export async function* readDownloadChunks(
  response: Response,
  signal: AbortSignal,
): AsyncGenerator<Uint8Array> {
  signal.throwIfAborted();
  if (!response.body) return;
  const reader = response.body.getReader();
  let closed = false;
  try {
    while (true) {
      const next = await reader.read();
      signal.throwIfAborted();
      if (next.done) {
        closed = true;
        return;
      }
      yield next.value;
    }
  } finally {
    if (!closed) await reader.cancel();
    reader.releaseLock();
  }
}

/** Content-Length describes encoded bytes when Content-Encoding is present. */
export async function readDownloadBlob(
  response: Response,
  options: {
    readonly size?: number;
    readonly onProgress?: DownloadProgress;
  },
  signal: AbortSignal,
): Promise<Blob> {
  const length = response.headers.get("Content-Length");
  const total =
    options.size ??
    (!response.headers.has("Content-Encoding") && length !== null
      ? Number(length)
      : 0);
  let loaded = 0;
  const chunks: Uint8Array[] = [];
  options.onProgress?.(total > 0 ? 0 : null);
  for await (const chunk of readDownloadChunks(response, signal)) {
    chunks.push(chunk);
    loaded += chunk.byteLength;
    options.onProgress?.(
      total > 0 ? Math.min(99, Math.floor((loaded / total) * 100)) : null,
    );
  }
  const blob = new Blob(chunks as BlobPart[], {
    type: response.headers.get("Content-Type") ?? "",
  });
  options.onProgress?.(100);
  return blob;
}
