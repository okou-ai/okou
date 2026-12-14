import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import { toast } from "@okouai/ui/components/ui/sonner";
import { makeZip, predictLength } from "client-zip";
import { i18n } from "../../i18n/index.ts";
import { createDeferredPromise } from "../utils.ts";

type Member = { name: string; input: File } | { name: string; input?: never };

function readEntry<T>(
  read: (success: (result: T) => void, failure: ErrorCallback) => void,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const pending = createDeferredPromise<T>({ rejection: "owner" }, signal);
  read(
    (value) => {
      if (!pending.settled()) {
        pending.resolve(value);
      }
    },
    (error) => {
      if (!pending.settled()) {
        pending.reject(error);
      }
    },
  );
  return pending.promise;
}

async function* members(
  entry: FileSystemEntry,
  parent: string,
  signal: AbortSignal,
): AsyncGenerator<Member> {
  signal.throwIfAborted();
  // A backslash in a POSIX filename can become a path separator on extraction.
  if (
    !entry.name ||
    entry.name === "." ||
    entry.name === ".." ||
    /[\\/]/u.test(entry.name)
  ) {
    throw new Error("Invalid ZIP path component");
  }
  const name = parent + entry.name;
  if (entry.isFile) {
    const file = entry as FileSystemFileEntry;
    const input = await readEntry<File>(file.file.bind(file), signal);
    yield { name, input };
    return;
  }

  // Emit directories too, so an empty folder survives extraction.
  yield { name: name + "/" };
  const reader = (entry as FileSystemDirectoryEntry).createReader();
  // Chromium returns at most 100 entries per batch. Only [] means EOF.
  for (;;) {
    const batch = await readEntry<FileSystemEntry[]>(
      reader.readEntries.bind(reader),
      signal,
    );
    if (!batch.length) {
      return;
    }
    for (const child of batch) {
      yield* members(child, name + "/", signal);
    }
  }
}

async function archive(entry: FileSystemEntry, signal: AbortSignal) {
  // Collect file handles, not their contents. Check the exact ZIP size
  // (including headers and paths) before reading potentially gigabytes.
  const files: Member[] = [];
  for await (const member of members(entry, "", signal)) {
    // client-zip writes a 16-bit entry count for archives under 4 GiB.
    if (files.length === 65_535) {
      throw new Error("Too many ZIP entries");
    }
    files.push(member);
  }
  signal.throwIfAborted();
  if (predictLength(files) > MAX_ATTACHMENT_UPLOAD_BYTES) {
    return "too-large";
  }
  const stream = makeZip(files).pipeThrough(new TransformStream(), { signal });
  return await new Response(stream).blob();
}

export function folderUpload(entry: FileSystemEntry) {
  // Leave room for the suffix within the upload contract’s 255 character limit.
  const name =
    entry.name.slice(0, 251).replace(/[\uD800-\uDBFF]$/u, "") + ".zip";
  const type = "application/zip";
  return {
    name,
    type,
    async loadFile(signal: AbortSignal) {
      const [result] = await Promise.allSettled([archive(entry, signal)]);
      signal.throwIfAborted();
      if (result.status === "fulfilled" && result.value !== "too-large") {
        return new File([result.value], name, { type });
      }
      toast.error(
        result.status === "fulfilled"
          ? i18n.t(
              ($) => {
                return $.chat.attachments.fileTooLarge;
              },
              { filename: name },
            )
          : i18n.t(
              ($) => {
                return $.chat.attachments.uploadFailed;
              },
              { filename: name },
            ),
      );
      return null;
    },
  };
}
