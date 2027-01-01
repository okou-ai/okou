import type { SuggestionDirection } from "../../lib/posthog.ts";
import { delay } from "signal-timers";
import { IN_VITEST } from "../../env.ts";
import { uploadResource } from "../../lib/resource-fetch.ts";
import {
  StorageUploadError,
  type StorageUploadContext,
  type StorageUploadObservation,
} from "../../lib/storage-upload-error.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { resetSignal, waitLoopUntil } from "../utils.ts";
import {
  createImageLoadSignals,
  type ImageLoadSignals,
} from "../image-load.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import type {
  PersistedAttachment,
  UserMessageDocument,
  ChatThreadDraftRequest,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { UploadPrepareResponse } from "@okouai/api-contracts/contracts/uploads";
import { uploadsContract } from "@okouai/api-contracts/client/uploads";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import { toast } from "@okouai/ui/components/ui/sonner";
import {
  messageDocumentToPrompt,
  prependMessageDocument,
  userMessageVoiceClipIds,
  type EditorDocumentSnapshot,
  type RestoredDraftState,
} from "./user-message-document-codec.ts";
import { i18n } from "../../i18n/index.ts";
import {
  createAttachmentPreviewSignals,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { canonicalUserMessageFileUrl } from "../chat-page/user-message-files.ts";
import { mediaQuotes, type MediaQuote } from "../../lib/media-quote.ts";
import { createObjectUrlResource } from "../object-url-resource.ts";

// ---------------------------------------------------------------------------
// Attachment types
// ---------------------------------------------------------------------------

export interface AttachmentFileInfo {
  id: string;
  url: string;
  contentType: string;
  size: number;
}

type AttachmentUploadSource =
  | File
  | {
      readonly name: string;
      readonly type: string;
      readonly loadFile: (signal: AbortSignal) => Promise<File | null>;
    };

function uploadFileInfo(
  file: Pick<AttachmentFileInfo, "id" | "url">,
  contentType: string,
  size: number,
): AttachmentFileInfo {
  return { id: file.id, url: file.url, size, contentType };
}

const MULTIPART_UPLOAD_THRESHOLD_BYTES = 5 * 1024 * 1024;

function uploadContentTypeByExtension(ext: string): string | undefined {
  const contentTypeByExtension: Record<string, string | undefined> = {
    aac: "audio/aac",
    "7z": "application/x-7z-compressed",
    ai: "application/postscript",
    avif: "image/avif",
    bmp: "image/bmp",
    bz2: "application/x-bzip2",
    csv: "text/csv",
    db: "application/vnd.sqlite3",
    doc: "application/msword",
    docm: "application/vnd.ms-word.document.macroenabled.12",
    docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    dotm: "application/vnd.ms-word.template.macroenabled.12",
    dotx: "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
    epub: "application/epub+zip",
    flac: "audio/flac",
    gif: "image/gif",
    gz: "application/gzip",
    har: "application/json",
    heic: "image/heic",
    heif: "image/heif",
    htm: "text/html",
    html: "text/html",
    jpeg: "image/jpeg",
    jpg: "image/jpeg",
    json: "application/json",
    key: "application/vnd.apple.keynote",
    m4a: "audio/mp4",
    md: "text/markdown",
    mov: "video/quicktime",
    mp3: "audio/mpeg",
    mp4: "video/mp4",
    mpga: "audio/mpga",
    odp: "application/vnd.oasis.opendocument.presentation",
    ods: "application/vnd.oasis.opendocument.spreadsheet",
    odt: "application/vnd.oasis.opendocument.text",
    oga: "audio/ogg",
    ogg: "audio/ogg",
    opus: "audio/opus",
    numbers: "application/vnd.apple.numbers",
    pages: "application/vnd.apple.pages",
    parquet: "application/vnd.apache.parquet",
    pdf: "application/pdf",
    png: "image/png",
    potm: "application/vnd.ms-powerpoint.template.macroenabled.12",
    potx: "application/vnd.openxmlformats-officedocument.presentationml.template",
    ppsm: "application/vnd.ms-powerpoint.slideshow.macroenabled.12",
    ppsx: "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
    ppt: "application/vnd.ms-powerpoint",
    pptm: "application/vnd.ms-powerpoint.presentation.macroenabled.12",
    pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    psd: "image/vnd.adobe.photoshop",
    rar: "application/vnd.rar",
    rtf: "application/rtf",
    sqlite: "application/vnd.sqlite3",
    sqlite3: "application/vnd.sqlite3",
    svg: "image/svg+xml",
    tar: "application/x-tar",
    tgz: "application/gzip",
    tif: "image/tiff",
    tiff: "image/tiff",
    txt: "text/plain",
    tsv: "text/tab-separated-values",
    wav: "audio/wav",
    wave: "audio/wave",
    webm: "video/webm",
    webp: "image/webp",
    xls: "application/vnd.ms-excel",
    xlsb: "application/vnd.ms-excel.sheet.binary.macroenabled.12",
    xlsm: "application/vnd.ms-excel.sheet.macroenabled.12",
    xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    xltm: "application/vnd.ms-excel.template.macroenabled.12",
    xltx: "application/vnd.openxmlformats-officedocument.spreadsheetml.template",
    xml: "application/xml",
    xz: "application/x-xz",
    yaml: "application/yaml",
    yml: "application/yaml",
    zip: "application/zip",
  };
  return contentTypeByExtension[ext];
}

function inferUploadContentType(file: Pick<File, "name" | "type">): string {
  const explicitType = file.type.split(";")[0]?.trim().toLowerCase();
  if (explicitType && explicitType !== "application/octet-stream") {
    return explicitType;
  }
  const ext = file.name.split(".").pop()?.toLowerCase();
  return ext
    ? (uploadContentTypeByExtension(ext) ?? "application/octet-stream")
    : "application/octet-stream";
}

// The last retry needs a fresh signed upload and all of its parts.
const UPLOAD_RETRY_DELAYS_MS = [500, 1000, 1500] as const;
const RESTART_DELAY_MS = 2500;

function canRetryTransfer(observation: StorageUploadObservation): boolean {
  // Larger browser timers overflow and would retry before storage permits it.
  if (
    observation.retry_after_ms !== undefined &&
    observation.retry_after_ms > 2_147_483_647
  ) {
    return false;
  }
  const status = observation.response_status;
  return (
    observation.request_event !== "load" ||
    status === 0 ||
    status === 408 ||
    status === 425 ||
    status === 429 ||
    (status >= 500 && status < 600)
  );
}

// The browser may keep the File object after it loses access to the bytes.
async function probeUploadSource(file: File): Promise<void> {
  await file.slice(0, 1).arrayBuffer();
}

async function finishFailedTransfer(
  file: File,
  failure: StorageUploadObservation,
  signal: AbortSignal,
): Promise<StorageUploadObservation> {
  const retry = !failure.restarted && canRetryTransfer(failure);
  const [source, backoff] = await Promise.allSettled([
    probeUploadSource(file),
    retry
      ? delay(IN_VITEST ? 0 : (failure.retry_after_ms ?? RESTART_DELAY_MS), {
          signal,
        })
      : undefined,
  ]);
  signal.throwIfAborted();
  if (backoff.status === "rejected") {
    throw backoff.reason;
  }
  return {
    ...failure,
    source_probe: source.status === "fulfilled" ? "readable" : "unavailable",
  };
}

async function uploadPart(
  uploadUrl: string,
  body: Blob,
  headers: Readonly<Record<string, string>>,
  context: StorageUploadContext & {
    readonly onProgress?: (bytes: number) => void;
  },
  signal: AbortSignal,
): Promise<StorageUploadObservation | undefined> {
  let attempts = context.restarted ? UPLOAD_RETRY_DELAYS_MS.length + 1 : 0;
  let failure: StorageUploadObservation | undefined;
  await waitLoopUntil(
    async (attemptSignal) => {
      attempts += 1;
      const observation = await uploadResource(
        uploadUrl,
        body,
        headers,
        { ...context, attempt: attempts },
        attemptSignal,
      );
      attemptSignal.throwIfAborted();
      const status = observation.response_status;
      if (
        observation.request_event === "load" &&
        status >= 200 &&
        status < 300
      ) {
        context.onProgress?.(body.size);
        return true;
      }
      const nextIntervalMs = UPLOAD_RETRY_DELAYS_MS.at(attempts - 1);
      if (nextIntervalMs !== undefined && canRetryTransfer(observation)) {
        return { nextIntervalMs: observation.retry_after_ms ?? nextIntervalMs };
      }
      failure = observation;
      return true;
    },
    0,
    signal,
  );
  signal.throwIfAborted();
  return failure;
}

const prepareUpload$ = command(
  async (
    { get },
    file: File,
    privateArtifact: boolean,
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(uploadsContract);
    const contentType = inferUploadContentType(file);
    return await accept(
      (privateArtifact ? client.preparePrivate : client.prepare)({
        body: {
          ...(privateArtifact ? { requirePrivateArtifact: true } : {}),
          filename: file.name,
          contentType,
          size: file.size,
          ...(file.size >= MULTIPART_UPLOAD_THRESHOLD_BYTES
            ? { multipart: true as const }
            : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
  },
);

interface UploadSource {
  file: File;
  uploadedBytes$: State<number> | undefined;
  privateArtifact: boolean;
}

const uploadMultipart$ = command(
  async (
    { get, set },
    { file, uploadedBytes$ }: UploadSource,
    prepared: Extract<UploadPrepareResponse, { multipart: unknown }>,
    restarted: boolean,
    signal: AbortSignal,
  ): Promise<AttachmentFileInfo | StorageUploadObservation> => {
    const { size } = file;
    const client = get(apiClient$)(uploadsContract);
    const multipart = prepared.multipart;
    let nextPart = 0;
    const workers = Array.from(
      { length: Math.min(4, multipart.parts.length) },
      async () => {
        // Once any worker exits (exhaustion, cancellation or failure), stop
        // assigning new parts. Already-started transfers still drain below.
        using _queue = {
          [Symbol.dispose]() {
            nextPart = multipart.parts.length;
          },
        };
        while (nextPart < multipart.parts.length) {
          signal.throwIfAborted();
          const part = multipart.parts[nextPart++];
          if (!part) {
            return;
          }
          const start = (part.partNumber - 1) * multipart.partSize;
          const end = Math.min(start + multipart.partSize, size);
          let transferredBytes = 0;
          const failure = await uploadPart(
            part.uploadUrl,
            file.slice(start, end, prepared.contentType),
            { "content-type": prepared.contentType },
            {
              file_id: prepared.id,
              file_size: size,
              restarted,
              part_number: part.partNumber,
              part_count: multipart.parts.length,
              onProgress: (bytes) => {
                if (uploadedBytes$ && bytes > transferredBytes) {
                  const delta = bytes - transferredBytes;
                  transferredBytes = bytes;
                  set(uploadedBytes$, (total) => {
                    return total + delta;
                  });
                }
              },
            },
            signal,
          );
          if (failure) {
            return failure;
          }
        }
        return undefined;
      },
    );
    // Drain active transfers before reporting failure or finalizing the file.
    const outcomes = await Promise.allSettled(workers);
    signal.throwIfAborted();
    const failures: StorageUploadObservation[] = [];
    for (const outcome of outcomes) {
      if (outcome.status === "rejected") {
        throw outcome.reason;
      }
      if (outcome.value) {
        failures.push(outcome.value);
      }
    }
    const failure =
      failures.find((item) => {
        return !canRetryTransfer(item);
      }) ?? failures[0];
    if (failure) {
      return await finishFailedTransfer(file, failure, signal);
    }

    const completed = await accept(
      client.completeMultipart({
        body: {
          id: prepared.id,
          filename: prepared.filename,
          uploadId: multipart.uploadId,
          partCount: multipart.parts.length,
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    return uploadFileInfo(completed.body, prepared.contentType, size);
  },
);

const uploadOnce$ = command(
  async (
    { get, set },
    source: UploadSource,
    restarted: boolean,
    signal: AbortSignal,
  ): Promise<AttachmentFileInfo | StorageUploadObservation> => {
    const { file, uploadedBytes$, privateArtifact } = source;
    signal.throwIfAborted();
    if (uploadedBytes$) {
      set(uploadedBytes$, 0);
    }
    const { size } = file;
    const client = get(apiClient$)(uploadsContract);
    const prepared = await set(prepareUpload$, file, privateArtifact, signal);
    signal.throwIfAborted();

    if ("multipart" in prepared.body) {
      return await set(
        uploadMultipart$,
        source,
        prepared.body,
        restarted,
        signal,
      );
    }

    signal.throwIfAborted();
    const failure = await uploadPart(
      prepared.body.uploadUrl,
      file,
      {
        "content-type": prepared.body.contentType,
        ...prepared.body.uploadHeaders,
      },
      {
        file_id: prepared.body.id,
        file_size: size,
        restarted,
        part_number: 1,
        part_count: 1,
        onProgress: (bytes) => {
          if (uploadedBytes$) {
            set(uploadedBytes$, (previous) => {
              return Math.max(previous, bytes);
            });
          }
        },
      },
      signal,
    );
    signal.throwIfAborted();

    if (failure) {
      return !restarted && canRetryTransfer(failure)
        ? await finishFailedTransfer(file, failure, signal)
        : failure;
    }

    if (
      privateArtifact ||
      parseArtifactReference(prepared.body.url, location.origin)
    ) {
      const completed = await accept(
        client.complete({
          body: { id: prepared.body.id },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      return uploadFileInfo(completed.body, completed.body.contentType, size);
    }
    return uploadFileInfo(prepared.body, prepared.body.contentType, size);
  },
);

/** Only failed PUTs may trigger a restart. Preparation and completion errors propagate. */
export const uploadFileToStorage$ = command(
  async (
    { set },
    file: File,
    uploadedBytes$: State<number> | undefined,
    privateArtifact: boolean,
    signal: AbortSignal,
  ): Promise<AttachmentFileInfo> => {
    const source = { file, uploadedBytes$, privateArtifact };
    const first = await set(uploadOnce$, source, false, signal);
    signal.throwIfAborted();
    if (!("request_event" in first)) {
      return first;
    }
    let failure = first;
    if (canRetryTransfer(first) && first.source_probe === "readable") {
      const fresh = await set(uploadOnce$, source, true, signal);
      signal.throwIfAborted();
      if (!("request_event" in fresh)) {
        return fresh;
      }
      failure = fresh;
    }
    toast.error(
      i18n.t(
        ($) => {
          return $.chat.attachments.uploadFailed;
        },
        { filename: file.name },
      ),
    );
    throw new StorageUploadError(failure);
  },
);

interface ComposerAttachmentPreview extends AttachmentPreviewSignals {
  readonly url: string;
}

export interface ChatAttachment {
  /** Stable identity for this attachment inside its owning composer. */
  key: string;
  readonly source: "upload" | "restored";
  /** Persisted identity available synchronously for restored references. */
  readonly restoredFileId?: string;
  /** Persisted file id once known (immediately for restored files, after upload completes for local uploads). */
  readonly fileId$: Computed<string | null>;
  filename: string;
  contentType: string;
  /** Load state of the chip's image thumbnail, for image attachments. */
  imageLoad: ImageLoadSignals;
  /** Reactive file info (id + url) — loading while uploading, hasData when done. */
  fileInfo$: Computed<Promise<AttachmentFileInfo | null>>;
  /** Null while the source bytes are being fetched. */
  uploadPercent$: Computed<number | null>;
  preview$: Computed<Promise<ComposerAttachmentPreview | null>>;
  /** Only local uploads can be cancelled. */
  cancel$?: Command<void, []>;
  readonly recovery?: {
    readonly readable$: Computed<Promise<boolean>>;
    readonly retry$: Command<Promise<void>, [AbortSignal]>;
  };
}

// 3x target for the h-9 w-9 (36x36) composer media chip thumbnail.
const COMPOSER_THUMBNAIL_SIZE = { width: 120, height: 120 } as const;

function createComposerAttachmentPreview(
  url: string,
  contentType: string,
): ComposerAttachmentPreview {
  return {
    url,
    ...createAttachmentPreviewSignals(url, {
      contentType,
      thumbnailSize: COMPOSER_THUMBNAIL_SIZE,
    }),
  };
}

function createAttachmentRecovery(
  failedFile$: State<File | null>,
  upload$: Command<
    Promise<AttachmentFileInfo | null>,
    [AttachmentUploadSource, AbortSignal]
  >,
): NonNullable<ChatAttachment["recovery"]> {
  return {
    readable$: computed(async (get) => {
      const file = get(failedFile$);
      if (!file) {
        return false;
      }
      await probeUploadSource(file);
      return true;
    }),
    retry$: command(async ({ get, set }, signal: AbortSignal) => {
      signal.throwIfAborted();
      const file = get(failedFile$);
      if (!file) {
        return;
      }
      set(failedFile$, null);
      await set(upload$, file, signal);
    }),
  };
}

function createChatAttachment({ name, type }: Pick<File, "name" | "type">) {
  const contentType = inferUploadContentType({ name, type });
  const imageLoad = createImageLoadSignals();
  const resetSignal$ = resetSignal();
  const localPreview$ = state<ComposerAttachmentPreview | null>(null);
  const uploadedBytes$ = state(0);
  const uploadSize$ = state<number | null>(null);
  const uploadedFileId$ = state<string | null>(null);
  // Retain the selected bytes only while a failed chip owns them. Never keep
  // a provider's download callback or its credentials for a storage retry.
  const failedFile$ = state<File | null>(null);
  const internalUpload$ = state<Promise<AttachmentFileInfo | null>>(
    Promise.resolve(null),
  );
  const fileInfo$ = computed((get) => {
    return get(internalUpload$);
  });
  const cancel$ = command(({ set }) => {
    set(resetSignal$);
    set(failedFile$, null);
    set(uploadedFileId$, null);
  });

  const transfer$ = command(
    async ({ set }, source: AttachmentUploadSource, signal: AbortSignal) => {
      const file =
        "loadFile" in source ? await source.loadFile(signal) : source;
      signal.throwIfAborted();
      if (file === null) {
        return null;
      }
      set(uploadSize$, file.size);
      const localResource =
        contentType.startsWith("image/") || contentType.startsWith("video/")
          ? createObjectUrlResource(file, signal)
          : null;
      set(
        localPreview$,
        localResource
          ? createComposerAttachmentPreview(localResource.url, contentType)
          : null,
      );
      let uploaded: AttachmentFileInfo | null = null;
      using _preview = {
        [Symbol.dispose]() {
          if (!uploaded) {
            localResource?.release();
            set(localPreview$, null);
            if (!signal.aborted) {
              set(failedFile$, file);
            }
          }
        },
      };
      uploaded = await set(
        uploadFileToStorage$,
        file,
        uploadedBytes$,
        false,
        signal,
      );
      signal.throwIfAborted();
      set(uploadedFileId$, uploaded.id);
      return uploaded;
    },
  );

  const upload$ = command(
    ({ set }, source: AttachmentUploadSource, parent: AbortSignal) => {
      const signal = set(resetSignal$, parent);
      set(uploadedFileId$, null);
      const promise = set(transfer$, source, signal);
      set(internalUpload$, promise);
      return promise;
    },
  );

  const attachment: ChatAttachment = {
    key: crypto.randomUUID(),
    source: "upload",
    fileId$: computed((get) => {
      return get(uploadedFileId$);
    }),
    filename: name,
    contentType,
    imageLoad,
    fileInfo$,
    recovery: createAttachmentRecovery(failedFile$, upload$),
    uploadPercent$: computed((get) => {
      const size = get(uploadSize$);
      return size === null
        ? null
        : Math.min(
            99,
            Math.floor((get(uploadedBytes$) / Math.max(1, size)) * 100),
          );
    }),
    preview$: computed(async (get) => {
      // Keep the local source through completion; switching to a remote
      // thumbnail would decode it again and flash the uploading preview.
      const local = get(localPreview$);
      if (local) {
        return local;
      }
      const info = await get(fileInfo$);
      return info
        ? createComposerAttachmentPreview(
            canonicalUserMessageFileUrl(info.id),
            info.contentType,
          )
        : null;
    }),
    cancel$,
  };
  const hasFailedFile$ = computed((get) => {
    return get(failedFile$) !== null;
  });
  return { attachment, upload$, hasFailedFile$ };
}

// ---------------------------------------------------------------------------
// DraftSignals — encapsulates per-thread composer state
// ---------------------------------------------------------------------------

export interface PendingThreadIdentity {
  readonly intent: string;
  readonly threadId: string;
  readonly clientEventId: string;
  readonly chatThreadEventId: string;
}

export interface DraftSnapshot {
  readonly input: string;
  readonly document: EditorDocumentSnapshot | null;
  readonly attachments: readonly ChatAttachment[];
  readonly quotedMedia: readonly MediaQuote[];
  readonly voiceClipIds: readonly string[];
  readonly direction: SuggestionDirection | undefined;
}

export interface DraftSignals {
  readSnapshot$: Command<DraftSnapshot, []>;
  matchesSnapshot$: Command<boolean, [DraftSnapshot]>;
  suggestionDirection$: Computed<SuggestionDirection | undefined>;
  reserveThreadIdentity$: Command<PendingThreadIdentity, [string]>;
  confirmThreadIdentity$: Command<void, [string]>;
  hasLocalInput$: Computed<boolean>;
  input$: Computed<string>;
  hasInput$: Computed<boolean>;
  setInput$: Command<void, [string]>;
  prependComposerDraft$: Command<
    Promise<boolean> | undefined,
    [ChatThreadDraftRequest, AbortSignal]
  >;
  reconcileComposerDraft$: Command<Promise<boolean>, [AbortSignal]>;
  composerDraftHandoff$: Computed<{
    readonly needsRemoteMerge: boolean;
  } | null>;
  finishComposerDraftHandoff$: Command<
    Promise<boolean>,
    [RestoredDraftState | null, AbortSignal]
  >;
  setInputSyncTarget$: Command<void, [DraftInputSyncTarget | null]>;
  takeRestoredUserMessage$: Command<UserMessageDocument | null, []>;
  peekRestoredUserMessage$: Command<UserMessageDocument | null, []>;
  readEditorDocument$: Command<EditorDocumentSnapshot | null, []>;
  setEditorDocument$: Command<void, [EditorDocumentSnapshot | null]>;
  attachments$: Computed<ChatAttachment[]>;
  /** Null blocks submission until the user retries or removes a failed upload. */
  usableAttachments$: Computed<Promise<ChatAttachment[] | null>>;
  uploadAttachment$: Command<
    Promise<void>,
    [AttachmentUploadSource, AbortSignal]
  >;
  /**
   * Adds persisted attachments to the draft and drops the ones whose artifact
   * no longer resolves for this account.
   */
  restoreAttachments$: Command<
    Promise<boolean>,
    [RestorableAttachment[], AbortSignal]
  >;
  removeAttachment$: Command<void, [ChatAttachment]>;
  quotedMedia$: Computed<readonly MediaQuote[]>;
  addQuotedMedia$: Command<void, [MediaQuote]>;
  removeQuotedMedia$: Command<void, [string]>;
  voiceClipIds$: Computed<readonly string[]>;
  appendVoiceClips$: Command<void, [readonly string[]]>;
  clearVoiceClips$: Command<void, []>;
  dragOver$: Computed<boolean>;
  setDragOver$: Command<void, [boolean]>;
  /** Reset all draft state (input, template, attachments). Called after send. */
  clear$: Command<void, []>;
  /**
   * Seed draft from persisted server data. Only called when local cache was
   * empty. The draft is visible immediately; the returned promise settles once
   * unresolvable attachments have been dropped.
   */
  seed$: Command<Promise<boolean>, [DraftSeed, AbortSignal]>;
}

interface DraftSeed {
  suggestionDirection?: SuggestionDirection;
  content: string;
  userMessage: UserMessageDocument | null;
  attachments: ChatAttachment[];
}

export interface DraftInputSyncTarget {
  syncInput(value: string): void;
  syncUserMessage(value: UserMessageDocument | null): void;
}

/**
 * Attachment metadata a caller can restore into a draft.
 *
 * `url` is optional because a caller can legitimately hold only an artifact id:
 * the desktop recording handoff arrives as upload ids in a URL and has no
 * stored URL to pass. `fileInfo$` signs one against the owning API in that
 * case. A caller that does carry the persisted URL keeps it, so re-saving the
 * draft persists the canonical artifact URL instead of a short-lived signed one.
 */
export type RestorableAttachment = Omit<PersistedAttachment, "url"> & {
  readonly url?: string;
};

const noAttachmentUploadProgress$ = computed(() => {
  return null;
});

/**
 * Reconstructs a ChatAttachment from persisted attachment metadata.
 *
 * The persisted id is an externally managed reference: the artifact is stored
 * per user, so a saved draft, a forwarded message, or a pasted chat payload can
 * carry an id the current account cannot read. `fileInfo$` resolves it once
 * against the current account and reports `null` when it no longer resolves,
 * instead of asserting the file is still reachable.
 *
 */
export function createRestoredAttachment(
  persisted: RestorableAttachment,
): ChatAttachment {
  const restored$ = computed(async (get) => {
    const client = get(apiClient$)(webFilesContract);
    const resolved = await accept(
      client.fileUrl({
        query: { file_id: persisted.id },
      }),
      [200, 404],
    );
    return resolved.status === 404
      ? null
      : {
          fileInfo: {
            id: persisted.id,
            url: persisted.url ?? resolved.body.url,
            contentType: persisted.contentType,
            size: persisted.size,
          },
          preview: createAttachmentPreviewSignals(
            canonicalUserMessageFileUrl(persisted.id),
            {
              contentType: persisted.contentType,
              thumbnailSize: COMPOSER_THUMBNAIL_SIZE,
              resolvedToken: {
                token: resolved.body.url,
                previewImageUrl: resolved.body.previewImageUrl,
                expiresAt: resolved.body.expiresAt,
                publicUrl: resolved.body.publicUrl,
              },
            },
          ),
        };
  });
  const fileInfo$ = computed(
    async (get): Promise<AttachmentFileInfo | null> => {
      return (await get(restored$))?.fileInfo ?? null;
    },
  );
  return {
    key: crypto.randomUUID(),
    source: "restored",
    restoredFileId: persisted.id,
    fileId$: computed(() => {
      return persisted.id;
    }),
    filename: persisted.filename,
    contentType: persisted.contentType,
    imageLoad: createImageLoadSignals(),
    fileInfo$,
    uploadPercent$: noAttachmentUploadProgress$,
    preview$: computed(async (get) => {
      const restored = await get(restored$);
      return restored
        ? {
            url: canonicalUserMessageFileUrl(persisted.id),
            ...restored.preview,
          }
        : null;
    }),
  };
}

/** Fixed id so repeated restores replace the toast instead of stacking. */
const UNAVAILABLE_ATTACHMENT_TOAST_ID = "chat-attachment-unavailable";

/**
 * Tells the user which attachments no longer resolve and returns the message so
 * a caller can reuse it to abort. Re-uploading is the only fix, so the copy
 * says that rather than offering a retry.
 */
function reportUnavailableAttachments(filenames: readonly string[]): void {
  const message =
    filenames.length === 1
      ? i18n.t(
          ($) => {
            return $.chat.attachments.unavailable;
          },
          { filename: filenames[0] },
        )
      : i18n.t(
          ($) => {
            return $.chat.attachments.unavailableCount;
          },
          { count: filenames.length },
        );
  toast.warning(message, { id: UNAVAILABLE_ATTACHMENT_TOAST_ID });
}

function createDraftInputSignals(
  draftDocument: ReturnType<typeof createDraftDocumentSignals>,
) {
  const internalDirection$ = state<SuggestionDirection | undefined>(undefined);
  const internalInput$ = state<string | undefined>(undefined);
  const hasLocalInput$ = computed((get) => {
    return get(internalInput$) !== undefined;
  });
  const internalInputSyncTarget$ = state<DraftInputSyncTarget | null>(null);
  const input$ = computed((get) => {
    return get(internalInput$) ?? "";
  });
  const hasInput$ = computed((get) => {
    return (get(internalInput$) ?? "").trim().length > 0;
  });
  const syncInput$ = command(({ get }, value: string) => {
    get(internalInputSyncTarget$)?.syncInput(value);
  });
  const setInputSyncTarget$ = command(
    ({ set }, target: DraftInputSyncTarget | null) => {
      set(internalInputSyncTarget$, target);
    },
  );
  const setInput$ = command(({ set }, value: string) => {
    set(draftDocument.setRestoredUserMessage$, null);
    set(syncInput$, value);
    set(internalInput$, value);
    if (!value.trim()) {
      set(internalDirection$, undefined);
    }
  });
  const seedInput$ = command(
    (
      { get, set },
      content: string,
      userMessage: UserMessageDocument | null,
      suggestionDirection: SuggestionDirection | undefined,
    ) => {
      set(internalInput$, content);
      set(internalDirection$, suggestionDirection);
      set(draftDocument.setRestoredUserMessage$, userMessage);
      const target = get(internalInputSyncTarget$);
      if (!target) {
        return;
      }
      if (userMessage) {
        target.syncUserMessage(userMessage);
        set(draftDocument.takeRestoredUserMessage$);
      } else {
        target.syncInput(content);
      }
    },
  );
  return {
    suggestionDirection$: computed((get) => {
      return get(internalDirection$);
    }),
    hasLocalInput$,
    input$,
    hasInput$,
    setInput$,
    seedInput$,
    setInputSyncTarget$,
  };
}

function createDraftDocumentSignals() {
  let restoredUserMessage: UserMessageDocument | null = null;
  let editorDocument: EditorDocumentSnapshot | null = null;
  const setRestoredUserMessage$ = command(
    (_context, value: UserMessageDocument | null) => {
      restoredUserMessage = value;
    },
  );
  const takeRestoredUserMessage$ = command(() => {
    const value = restoredUserMessage;
    restoredUserMessage = null;
    return value;
  });
  const peekRestoredUserMessage$ = command(() => {
    return restoredUserMessage;
  });
  const readEditorDocument$ = command(() => {
    return editorDocument;
  });
  const setEditorDocument$ = command(
    (_context, value: EditorDocumentSnapshot | null) => {
      editorDocument = value;
    },
  );
  return {
    setRestoredUserMessage$,
    takeRestoredUserMessage$,
    peekRestoredUserMessage$,
    readEditorDocument$,
    setEditorDocument$,
  };
}

/**
 * Drops attachments whose artifact no longer resolves for this account. Leaving
 * them in place strands the composer: the chip waits on a file it can never
 * load and every send is rejected, so removing them and saying so is the only
 * state the user can act on.
 */
function createReconcileRestoredAttachments(
  internalAttachments$: State<ChatAttachment[]>,
): Command<Promise<boolean>, [readonly ChatAttachment[], AbortSignal]> {
  return command(
    async (
      { get, set },
      attachments: readonly ChatAttachment[],
      signal: AbortSignal,
    ): Promise<boolean> => {
      const candidates = attachments.filter((attachment) => {
        return attachment.source === "restored";
      });
      if (candidates.length === 0) {
        return false;
      }
      const infos = await Promise.all(
        candidates.map((attachment) => {
          return get(attachment.fileInfo$);
        }),
      );
      signal.throwIfAborted();
      const currentAttachments = get(internalAttachments$);
      const unavailable = candidates.filter((attachment, index) => {
        return infos[index] === null && currentAttachments.includes(attachment);
      });
      if (unavailable.length > 0) {
        set(internalAttachments$, (prev) => {
          return prev.filter((attachment) => {
            return !unavailable.includes(attachment);
          });
        });
        reportUnavailableAttachments(
          unavailable.map((attachment) => {
            return attachment.filename;
          }),
        );
      }

      return unavailable.length > 0;
    },
  );
}

function createDraftLifecycleSignals({
  draftInput,
  draftDocument,
  internalAttachments$,
  internalQuotedMedia$,
  internalVoiceClipIds$,
  internalDragOver$,
  reconcileRestoredAttachments$,
}: {
  draftInput: ReturnType<typeof createDraftInputSignals>;
  draftDocument: ReturnType<typeof createDraftDocumentSignals>;
  internalAttachments$: State<ChatAttachment[]>;
  internalQuotedMedia$: State<readonly MediaQuote[]>;
  internalVoiceClipIds$: State<readonly string[]>;
  internalDragOver$: State<boolean>;
  reconcileRestoredAttachments$: Command<
    Promise<boolean>,
    [readonly ChatAttachment[], AbortSignal]
  >;
}) {
  const clear$ = command(({ get, set }) => {
    set(draftInput.setInput$, "");
    set(draftDocument.setRestoredUserMessage$, null);
    set(draftDocument.setEditorDocument$, null);
    const attachments = get(internalAttachments$);
    for (const attachment of attachments) {
      if (attachment.cancel$) {
        set(attachment.cancel$);
      }
    }
    if (attachments.length > 0) {
      set(internalAttachments$, []);
    }
    if (get(internalQuotedMedia$).length > 0) {
      set(internalQuotedMedia$, []);
    }
    if (get(internalVoiceClipIds$).length > 0) {
      set(internalVoiceClipIds$, []);
    }
    set(internalDragOver$, false);
  });

  const seed$ = command(
    ({ get, set }, seed: DraftSeed, signal: AbortSignal): Promise<boolean> => {
      signal.throwIfAborted();
      // Media chips serialize as a leading Markdown feedback part. Keep it
      // out of the editor on restore, or a subsequent send quotes it twice.
      const first = seed.userMessage?.parts[0];
      const quotes =
        first?.type === "feedback" && !first.note.length
          ? mediaQuotes(first)
          : undefined;
      const nextQuotes = quotes ?? [];
      const prevQuotes = get(internalQuotedMedia$);
      if (
        prevQuotes.length !== nextQuotes.length ||
        prevQuotes.some((item, index) => {
          const next = nextQuotes[index];
          return (
            !next ||
            item.kind !== next.kind ||
            item.label !== next.label ||
            item.url !== next.url ||
            item.thumbnail !== next.thumbnail
          );
        })
      ) {
        set(internalQuotedMedia$, nextQuotes);
      }
      let value = seed;
      if (quotes && seed.userMessage) {
        const parts = seed.userMessage.parts.slice(1);
        const userMessage = parts.length
          ? { ...seed.userMessage, parts }
          : null;
        value = {
          ...seed,
          userMessage,
          content: messageDocumentToPrompt(userMessage) ?? "",
        };
      }
      set(draftDocument.setEditorDocument$, null);
      const previousAttachments = get(internalAttachments$);
      const nextAttachmentSet = new Set(value.attachments);
      for (const attachment of previousAttachments) {
        if (!nextAttachmentSet.has(attachment) && attachment.cancel$) {
          set(attachment.cancel$);
        }
      }
      const attachmentsChanged =
        previousAttachments.length !== value.attachments.length ||
        previousAttachments.some((attachment, index) => {
          return attachment !== value.attachments[index];
        });
      if (attachmentsChanged) {
        set(internalAttachments$, value.attachments);
      }
      const nextVoiceClipIds = value.userMessage
        ? userMessageVoiceClipIds(value.userMessage)
        : [];
      const prevVoiceClipIds = get(internalVoiceClipIds$);
      if (
        prevVoiceClipIds.length !== nextVoiceClipIds.length ||
        prevVoiceClipIds.some((id, index) => {
          return id !== nextVoiceClipIds[index];
        })
      ) {
        set(internalVoiceClipIds$, nextVoiceClipIds);
      }
      set(
        draftInput.seedInput$,
        value.content,
        value.userMessage,
        value.suggestionDirection,
      );
      return set(reconcileRestoredAttachments$, value.attachments, signal);
    },
  );

  return { clear$, seed$ };
}

function createComposerDraftPrepend(
  {
    draftInput,
    draftDocument,
    internalAttachments$,
    internalVoiceClipIds$,
    seed$,
  }: {
    draftInput: ReturnType<typeof createDraftInputSignals>;
    draftDocument: ReturnType<typeof createDraftDocumentSignals>;
    internalAttachments$: State<ChatAttachment[]>;
    internalVoiceClipIds$: State<readonly string[]>;
    seed$: Command<Promise<boolean>, [DraftSeed, AbortSignal]>;
  },
  composerDraftHandoffState$: State<{
    readonly needsRemoteMerge: boolean;
  } | null>,
) {
  return command(
    ({ get, set }, value: ChatThreadDraftRequest, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!value.draftUserMessage) {
        throw new Error("Missing suggestion composer document");
      }
      const voiceClipIds = get(internalVoiceClipIds$);
      const hadLocalDraft =
        get(draftInput.hasLocalInput$) ||
        get(internalAttachments$).length > 0 ||
        voiceClipIds.length > 0;
      const current =
        set(draftDocument.readEditorDocument$)?.toMessageDocument({
          voiceClipIds,
        }) ??
        set(draftDocument.peekRestoredUserMessage$) ??
        (get(draftInput.input$).trim() || voiceClipIds.length > 0
          ? {
              version: 1 as const,
              parts: [
                ...(voiceClipIds.length > 0
                  ? [
                      {
                        type: "voice" as const,
                        clips: voiceClipIds.map((fileId) => {
                          return { fileId };
                        }),
                      },
                    ]
                  : []),
                ...(get(draftInput.input$).trim()
                  ? [{ type: "text" as const, text: get(draftInput.input$) }]
                  : []),
              ],
            }
          : null);
      const document = prependMessageDocument(value.draftUserMessage, current);
      const content = messageDocumentToPrompt(document);
      if (content === null) {
        throw new Error("Invalid suggestion composer document");
      }
      const prior = get(composerDraftHandoffState$);
      set(composerDraftHandoffState$, {
        needsRemoteMerge: prior?.needsRemoteMerge ?? !hadLocalDraft,
      });
      // seed$ installs the draft synchronously. A returned Promise means the
      // handoff was applied; rejection only describes remaining reconciliation.
      return set(
        seed$,
        {
          content,
          userMessage: document,
          suggestionDirection: value.suggestionPreset
            ? { ...value.suggestionPreset, direction_type: "preset" }
            : undefined,
          attachments: [
            ...get(internalAttachments$),
            ...(value.draftAttachments ?? []).map(createRestoredAttachment),
          ],
        },
        signal,
      );
    },
  );
}

function createComposerDraftHandoffSignals({
  draftInput,
  draftDocument,
  internalAttachments$,
  internalVoiceClipIds$,
  clear$,
  seed$,
  reconcileRestoredAttachments$,
}: {
  draftInput: ReturnType<typeof createDraftInputSignals>;
  draftDocument: ReturnType<typeof createDraftDocumentSignals>;
  internalAttachments$: State<ChatAttachment[]>;
  internalVoiceClipIds$: State<readonly string[]>;
  clear$: Command<void, []>;
  seed$: Command<Promise<boolean>, [DraftSeed, AbortSignal]>;
  reconcileRestoredAttachments$: Command<
    Promise<boolean>,
    [readonly ChatAttachment[], AbortSignal]
  >;
}) {
  const reconcileComposerDraft$ = command(
    ({ get, set }, signal: AbortSignal) => {
      signal.throwIfAborted();
      return set(
        reconcileRestoredAttachments$,
        get(internalAttachments$),
        signal,
      );
    },
  );
  const composerDraftHandoffState$ = state<{
    readonly needsRemoteMerge: boolean;
  } | null>(null);
  const composerDraftHandoff$ = computed((get) => {
    return get(composerDraftHandoffState$);
  });
  const clearWithComposerDraftHandoff$ = command(({ set }) => {
    set(clear$);
    set(composerDraftHandoffState$, null);
  });
  const prependComposerDraft$ = createComposerDraftPrepend(
    {
      draftInput,
      draftDocument,
      internalAttachments$,
      internalVoiceClipIds$,
      seed$,
    },
    composerDraftHandoffState$,
  );
  const finishComposerDraftHandoff$ = command(
    async (
      { get, set },
      restored: RestoredDraftState | null,
      signal: AbortSignal,
    ): Promise<boolean> => {
      signal.throwIfAborted();
      const handoff = get(composerDraftHandoffState$);
      if (!handoff) {
        return false;
      }
      // Persist the applied merge decision before resolving attachments so a
      // remount cannot prepend the same saved draft a second time.
      set(composerDraftHandoffState$, { needsRemoteMerge: false });
      if (handoff.needsRemoteMerge && restored) {
        const localInput = get(draftInput.input$);
        const voiceClipIds = get(internalVoiceClipIds$);
        const localDocument = set(draftDocument.peekRestoredUserMessage$) ??
          set(draftDocument.readEditorDocument$)?.toMessageDocument({
            voiceClipIds,
          }) ?? {
            version: 1 as const,
            parts: [
              ...(voiceClipIds.length > 0
                ? [
                    {
                      type: "voice" as const,
                      clips: voiceClipIds.map((fileId) => {
                        return { fileId };
                      }),
                    },
                  ]
                : []),
              ...(localInput.length > 0
                ? [{ type: "text" as const, text: localInput }]
                : []),
            ],
          };
        const mergedDocument = prependMessageDocument(
          localDocument,
          restored.userMessage,
        );
        const mergedContent = messageDocumentToPrompt(mergedDocument);
        if (mergedContent !== null) {
          await set(
            seed$,
            {
              suggestionDirection: get(draftInput.suggestionDirection$),
              content: mergedContent,
              userMessage: mergedDocument,
              attachments: [
                ...get(internalAttachments$),
                ...restored.attachments.map(createRestoredAttachment),
              ],
            },
            signal,
          );
        }
      }
      await set(reconcileComposerDraft$, signal);
      signal.throwIfAborted();
      set(composerDraftHandoffState$, null);
      return true;
    },
  );

  return {
    reconcileComposerDraft$,
    composerDraftHandoff$,
    clearWithComposerDraftHandoff$,
    prependComposerDraft$,
    finishComposerDraftHandoff$,
  };
}

function createDraftThreadIdentitySignals() {
  const pendingIdentity$ = state<PendingThreadIdentity | null>(null);
  const reserveThreadIdentity$ = command(({ get, set }, intent: string) => {
    const pending = get(pendingIdentity$);
    if (pending?.intent === intent) {
      return pending;
    }
    const identity = {
      intent,
      threadId: crypto.randomUUID(),
      clientEventId: crypto.randomUUID(),
      chatThreadEventId: crypto.randomUUID(),
    };
    set(pendingIdentity$, identity);
    return identity;
  });
  const confirmThreadIdentity$ = command(({ get, set }, threadId: string) => {
    if (get(pendingIdentity$)?.threadId === threadId) {
      set(pendingIdentity$, null);
    }
  });
  return { reserveThreadIdentity$, confirmThreadIdentity$ };
}

function createDraftVoiceClipSignals(
  internalVoiceClipIds$: State<readonly string[]>,
) {
  const voiceClipIds$ = computed((get) => {
    return get(internalVoiceClipIds$);
  });
  const appendVoiceClips$ = command(({ set }, fileIds: readonly string[]) => {
    if (fileIds.length === 0) {
      return;
    }
    set(internalVoiceClipIds$, (prev) => {
      return [...prev, ...fileIds];
    });
  });
  const clearVoiceClips$ = command(({ get, set }) => {
    if (get(internalVoiceClipIds$).length > 0) {
      set(internalVoiceClipIds$, []);
    }
  });
  return {
    voiceClipIds$,
    appendVoiceClips$,
    clearVoiceClips$,
  };
}

function createDraftAttachmentSignals(
  internalAttachments$: State<ChatAttachment[]>,
) {
  const attachments$ = computed((get) => {
    return get(internalAttachments$);
  });
  const usableAttachments$ = computed(async (get) => {
    const attachments = get(internalAttachments$);
    const infos = await Promise.allSettled(
      attachments.map((attachment) => {
        return get(attachment.fileInfo$);
      }),
    );
    if (
      attachments.some((attachment, index) => {
        return attachment.recovery && infos[index]?.status === "rejected";
      })
    ) {
      return null;
    }
    return attachments.filter((_attachment, index) => {
      const info = infos[index];
      return info?.status === "fulfilled" && info.value !== null;
    });
  });
  const removeAttachment$ = command(({ set }, attachment: ChatAttachment) => {
    if (attachment.cancel$) {
      set(attachment.cancel$);
    }
    set(internalAttachments$, (prev) => {
      return prev.filter((a) => {
        return a !== attachment;
      });
    });
  });
  const uploadAttachment$ = command(
    async (
      { get, set },
      source: AttachmentUploadSource,
      signal: AbortSignal,
    ) => {
      const { attachment, upload$, hasFailedFile$ } =
        createChatAttachment(source);
      const upload = set(upload$, source, signal);
      set(internalAttachments$, (prev) => {
        return [...prev, attachment];
      });
      let info: AttachmentFileInfo | null = null;
      using _placeholder = {
        [Symbol.dispose]() {
          if ("loadFile" in source && !info && !get(hasFailedFile$)) {
            set(removeAttachment$, attachment);
          }
        },
      };
      info = await upload;
      signal.throwIfAborted();
    },
  );
  const reconcileRestoredAttachments$ =
    createReconcileRestoredAttachments(internalAttachments$);
  const restoreAttachments$ = command(
    async (
      { set },
      persisted: RestorableAttachment[],
      signal: AbortSignal,
    ): Promise<boolean> => {
      if (persisted.length === 0) {
        return false;
      }
      const restored = persisted.map(createRestoredAttachment);
      set(internalAttachments$, (prev) => {
        return [...prev, ...restored];
      });
      return await set(reconcileRestoredAttachments$, restored, signal);
    },
  );
  return {
    reconcileRestoredAttachments$,
    signals: {
      attachments$,
      usableAttachments$,
      uploadAttachment$,
      restoreAttachments$,
      removeAttachment$,
    },
  };
}

export function createDraftSignals(): DraftSignals {
  const threadIdentity = createDraftThreadIdentitySignals();
  const draftDocument = createDraftDocumentSignals();
  const draftInput = createDraftInputSignals(draftDocument);
  const internalAttachments$ = state<ChatAttachment[]>([]);
  const internalQuotedMedia$ = state<readonly MediaQuote[]>([]);
  const internalVoiceClipIds$ = state<readonly string[]>([]);
  const draftAttachments = createDraftAttachmentSignals(internalAttachments$);
  const voiceClips = createDraftVoiceClipSignals(internalVoiceClipIds$);
  const quotedMedia$ = computed((get) => {
    return get(internalQuotedMedia$);
  });
  const addQuotedMedia$ = command(({ set }, item: MediaQuote) => {
    set(internalQuotedMedia$, (prev) => {
      if (
        prev.some((existing) => {
          return existing.url === item.url;
        })
      ) {
        return prev;
      }
      return [...prev, item];
    });
  });
  const removeQuotedMedia$ = command(({ set }, url: string) => {
    set(internalQuotedMedia$, (prev) => {
      return prev.filter((item) => {
        return item.url !== url;
      });
    });
  });
  const internalDragOver$ = state(false);

  const dragOver$ = computed((get) => {
    return get(internalDragOver$);
  });
  const setDragOver$ = command(({ set }, value: boolean) => {
    set(internalDragOver$, value);
  });

  const { clear$, seed$ } = createDraftLifecycleSignals({
    draftInput,
    draftDocument,
    internalAttachments$,
    internalQuotedMedia$,
    internalVoiceClipIds$,
    internalDragOver$,
    reconcileRestoredAttachments$:
      draftAttachments.reconcileRestoredAttachments$,
  });

  const {
    reconcileComposerDraft$,
    composerDraftHandoff$,
    clearWithComposerDraftHandoff$,
    prependComposerDraft$,
    finishComposerDraftHandoff$,
  } = createComposerDraftHandoffSignals({
    draftInput,
    draftDocument,
    internalAttachments$,
    internalVoiceClipIds$,
    clear$,
    seed$,
    reconcileRestoredAttachments$:
      draftAttachments.reconcileRestoredAttachments$,
  });

  // Read all independently mutable inputs together. Upload progress changes
  // the individual files' signals but does not replace the attachment list.
  const readSnapshot$ = command(({ get, set }): DraftSnapshot => {
    return {
      input: get(draftInput.input$),
      document: set(draftDocument.readEditorDocument$),
      attachments: get(internalAttachments$),
      quotedMedia: get(quotedMedia$),
      voiceClipIds: get(internalVoiceClipIds$),
      direction: get(draftInput.suggestionDirection$),
    };
  });
  const matchesSnapshot$ = command(({ set }, submitted: DraftSnapshot) => {
    const current = set(readSnapshot$);
    return (
      current.input === submitted.input &&
      current.document === submitted.document &&
      current.attachments === submitted.attachments &&
      current.quotedMedia === submitted.quotedMedia &&
      current.voiceClipIds === submitted.voiceClipIds &&
      current.direction === submitted.direction
    );
  });

  return {
    readSnapshot$,
    matchesSnapshot$,
    ...threadIdentity,
    ...draftInput,
    reconcileComposerDraft$,
    prependComposerDraft$,
    composerDraftHandoff$,
    finishComposerDraftHandoff$,
    takeRestoredUserMessage$: draftDocument.takeRestoredUserMessage$,
    peekRestoredUserMessage$: draftDocument.peekRestoredUserMessage$,
    readEditorDocument$: draftDocument.readEditorDocument$,
    setEditorDocument$: draftDocument.setEditorDocument$,
    ...draftAttachments.signals,
    quotedMedia$,
    addQuotedMedia$,
    removeQuotedMedia$,
    ...voiceClips,
    dragOver$,
    setDragOver$,
    clear$: clearWithComposerDraftHandoff$,
    seed$,
  };
}

// ---------------------------------------------------------------------------
// Draft storage — talk-page singleton
// ---------------------------------------------------------------------------

const internalTalkDraft$ = state(createDraftSignals());

export const talkDraft$ = computed((get) => {
  return get(internalTalkDraft$);
});

export const setTalkDraft$ = command(({ set }, draft: DraftSignals) => {
  set(internalTalkDraft$, draft);
});
