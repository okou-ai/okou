import { Zip, ZipDeflate, ZipPassThrough } from "fflate";

/**
 * Stream a hosted publication into a ZIP.
 *
 * Read up to four members concurrently, streaming each response into its ZIP
 * entry. Compressing everything makes a browser-side archive expensive and buys
 * almost nothing on images and fonts, so only redundant media types are deflated.
 */

export interface HostedPublicationMember {
  readonly path: string;
  readonly contentType: string;
  /** An API-authorized, revocable Site download address, when required. */
  readonly deliveryUrl?: string;
}

/** Media types whose bytes are already compressed by their own container. */
const STORED_MEDIA_TYPE_PATTERN =
  /^(?:image\/(?:png|jpeg|gif|webp|avif|heic|heif)|video\/|audio\/|font\/woff2?|application\/(?:zip|gzip|x-7z-compressed|x-rar-compressed|pdf|font-woff2?))/u;

function deflates(contentType: string): boolean {
  return !STORED_MEDIA_TYPE_PATTERN.test(
    contentType.split(";")[0]?.trim().toLowerCase() ?? "",
  );
}

function zipEntryName(path: string): string {
  return path.replace(/^\/+/u, "");
}

/** A member that could not be read; the archive cannot stand without it. */
class ZipMemberError extends Error {}

/**
 * Read one member and push it through its ZIP entry. The response body is
 * consumed as a stream so a large member never materializes as one buffer.
 */
async function pushMember(
  args: {
    readonly member: HostedPublicationMember;
    readonly baseUrl: string;
    readonly entry: ZipDeflate | ZipPassThrough;
    readonly flush: () => Promise<void>;
    readonly read: (
      url: string | URL,
      signal: AbortSignal,
    ) => Promise<Response>;
  },
  signal: AbortSignal,
): Promise<void> {
  const response = await args.read(
    args.member.deliveryUrl ?? new URL(args.member.path, args.baseUrl),
    signal,
  );
  signal.throwIfAborted();
  if (!response.ok || !response.body) {
    throw new ZipMemberError(`Hosted member unavailable: ${args.member.path}`);
  }

  const reader = response.body.getReader();
  let closed = false;
  try {
    let pending = await reader.read();
    while (!pending.done) {
      const chunk = pending.value;
      pending = await reader.read();
      signal.throwIfAborted();
      args.entry.push(chunk, pending.done);
      closed ||= pending.done;
      await args.flush();
    }
    // An empty member still needs the terminating push that closes its entry.
    if (!closed) {
      signal.throwIfAborted();
      args.entry.push(new Uint8Array(0), true);
      await args.flush();
    }
  } finally {
    if (!closed) await reader.cancel();
    reader.releaseLock();
  }
}

/**
 * Write every member of a publication as one ZIP, handing each produced chunk
 * to `write`. Returns false when a member could not be read, because an archive
 * missing members would misrepresent the publication.
 */
export async function writeHostedPublicationZip(
  args: {
    readonly members: readonly HostedPublicationMember[];
    readonly baseUrl: string;
    readonly write: (chunk: Uint8Array) => Promise<void> | void;
    readonly read: (
      url: string | URL,
      signal: AbortSignal,
    ) => Promise<Response>;
  },
  signal: AbortSignal,
): Promise<boolean> {
  const controller = new AbortController();
  const downloadSignal = AbortSignal.any([signal, controller.signal]);
  const produced: Uint8Array[] = [];
  let streamError: Error | null = null;
  const zip = new Zip((error, chunk) => {
    if (error) {
      streamError ??= error;
      return;
    }
    produced.push(chunk);
  });

  let writing = Promise.resolve();
  const flush = (): Promise<void> => {
    // Concurrent readers share one ordered sink, including async writers.
    writing = writing.then(async () => {
      downloadSignal.throwIfAborted();
      if (streamError) throw streamError;
      for (const chunk of produced.splice(0, produced.length)) {
        downloadSignal.throwIfAborted();
        await args.write(chunk);
        downloadSignal.throwIfAborted();
      }
    });
    return writing;
  };

  const members = args.members.values();
  const worker = async () => {
    try {
      for (const member of members) {
        downloadSignal.throwIfAborted();
        const entry = deflates(member.contentType)
          ? new ZipDeflate(zipEntryName(member.path))
          : new ZipPassThrough(zipEntryName(member.path));
        zip.add(entry);
        await pushMember(
          { member, baseUrl: args.baseUrl, entry, flush, read: args.read },
          downloadSignal,
        );
      }
    } catch (error) {
      // One missing member invalidates the archive. Stop its sibling readers.
      controller.abort(error);
      throw error;
    }
  };

  try {
    signal.throwIfAborted();
    // Await cancellation cleanup for every reader before returning to the caller.
    await Promise.allSettled(
      Array.from({ length: Math.min(4, args.members.length) }, worker),
    );
    downloadSignal.throwIfAborted();
    zip.end();
    await flush();
    return true;
  } catch (error) {
    zip.terminate();
    if (error instanceof ZipMemberError) {
      return false;
    }
    throw error;
  }
}
