import type { SuggestionDirection } from "../../lib/posthog.ts";
import { uploadResource } from "../../lib/resource-fetch.ts";
import type { StorageUploadContext } from "../../lib/storage-upload-error.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { isAbortError, resetSignal, waitLoopUntil } from "../utils.ts";
import {
  createImageLoadSignals,
  type ImageLoadSignals,
} from "../image-load.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import type {
  GenerationTemplateRequest,
  PersistedAttachment,
  UserMessageDocument,
  ImageAnnotation,
  ChatThreadDraft,
} from "@okouai/api-contracts/contracts/chat-threads";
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
import { flattenAnnotatedImage } from "./flatten-annotated-image.ts";
import {
  createAttachmentPreviewSignals,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { canonicalUserMessageFileUrl } from "../chat-page/user-message-files.ts";
import { isAnnotationMeaningful } from "./image-annotation.ts";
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

async function uploadPart(
  uploadUrl: string,
  body: Blob,
  headers: Readonly<Record<string, string>>,
  context: StorageUploadContext & {
    readonly onProgress?: (bytes: number) => void;
  },
  signal: AbortSignal,
): Promise<void> {
  let attempts = 0;
  await waitLoopUntil(
    async (attemptSignal) => {
      attempts += 1;
      const [result] = await Promise.allSettled([
        uploadResource(
          uploadUrl,
          body,
          headers,
          { ...context, attempt: attempts },
          attemptSignal,
        ),
      ]);
      attemptSignal.throwIfAborted();
      if (
        result.status === "fulfilled" &&
        result.value >= 200 &&
        result.value < 300
      ) {
        context.onProgress?.(body.size);
        return true;
      }
      if (result.status === "rejected") {
        if (isAbortError(result.reason) || attempts >= 5) {
          throw result.reason;
        }
        return false;
      }
      const status = result.value;
      if (
        attempts >= 5 ||
        !(status === 408 || status === 429 || status >= 500)
      ) {
        throw new Error(`storage returned ${String(status)}`);
      }
      return false;
    },
    500,
    signal,
  );
}

function throwStorageUploadFailure(
  filename: string,
  error: unknown,
  signal: AbortSignal,
): never {
  signal.throwIfAborted();
  if (!isAbortError(error)) {
    toast.error(
      i18n.t(
        ($) => {
          return $.chat.attachments.uploadFailed;
        },
        { filename },
      ),
    );
  }
  throw error;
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

/**
 * Presigns, transfers and finalizes one file, returning its canonical info.
 *
 * Extracted from the draft attachment closure so the send path can push a
 * flattened annotated copy through exactly the same route rather than growing
 * a second, subtly different uploader. The file body never travels through the
 * app runtime in either case.
 */
export const uploadFileToStorage$ = command(
  async (
    { get, set },
    file: File,
    uploadedBytes$: State<number> | undefined,
    privateArtifact: boolean,
    signal: AbortSignal,
  ): Promise<AttachmentFileInfo> => {
    const { size } = file;
    const client = get(apiClient$)(uploadsContract);
    const prepared = await set(prepareUpload$, file, privateArtifact, signal);
    signal.throwIfAborted();

    if ("multipart" in prepared.body) {
      const multipart = prepared.body.multipart;
      let nextPart = 0;
      let failed = false;
      const workers = Array.from(
        { length: Math.min(4, multipart.parts.length) },
        async () => {
          while (!failed) {
            signal.throwIfAborted();
            const part = multipart.parts[nextPart++];
            if (!part) {
              return;
            }
            const start = (part.partNumber - 1) * multipart.partSize;
            const end = Math.min(start + multipart.partSize, size);
            let transferredBytes = 0;
            const [result] = await Promise.allSettled([
              uploadPart(
                part.uploadUrl,
                file.slice(start, end, prepared.body.contentType),
                { "content-type": prepared.body.contentType },
                {
                  file_id: prepared.body.id,
                  file_size: size,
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
              ),
            ]);
            if (result.status === "rejected") {
              failed = true;
              throw result.reason;
            }
          }
        },
      );
      // Drain active transfers before reporting failure or finalizing the file.
      const outcomes = await Promise.allSettled(workers);
      signal.throwIfAborted();
      const failure = outcomes.find((outcome) => {
        return outcome.status === "rejected";
      });
      if (failure?.status === "rejected") {
        throwStorageUploadFailure(file.name, failure.reason, signal);
      }

      const completed = await accept(
        client.completeMultipart({
          body: {
            id: prepared.body.id,
            filename: prepared.body.filename,
            uploadId: multipart.uploadId,
            partCount: multipart.parts.length,
          },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      return uploadFileInfo(completed.body, prepared.body.contentType, size);
    }

    signal.throwIfAborted();
    const [transfer] = await Promise.allSettled([
      uploadPart(
        prepared.body.uploadUrl,
        file,
        {
          "content-type": prepared.body.contentType,
          ...prepared.body.uploadHeaders,
        },
        {
          file_id: prepared.body.id,
          file_size: size,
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
      ),
    ]);
    signal.throwIfAborted();
    if (transfer.status === "rejected") {
      throwStorageUploadFailure(file.name, transfer.reason, signal);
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

function createUploadAnnotatedCopy(
  args: {
    readonly filename: string;
    readonly fileInfo$: Computed<Promise<AttachmentFileInfo | null>>;
  },
  annotatedFileId$: State<string | null>,
) {
  return command(
    async (
      { get, set },
      annotations: ImageAnnotation,
      signal: AbortSignal,
    ): Promise<void> => {
      const original = await get(args.fileInfo$);
      signal.throwIfAborted();
      if (!original) {
        throw new Error("Original image is unavailable");
      }
      const preview = createAttachmentPreviewSignals(original.url);
      const [resourceUrl, shareUrl] = await Promise.all([
        get(preview.resourceUrl$),
        get(preview.shareUrl$),
      ]);
      signal.throwIfAborted();
      const flattened = await flattenAnnotatedImage(
        shareUrl ?? resourceUrl,
        annotations,
        args.filename,
        signal,
      );
      const uploaded = await set(
        uploadFileToStorage$,
        flattened.file,
        undefined,
        false,
        signal,
      );
      // Replacement, removal and teardown must not install an older derivative.
      signal.throwIfAborted();
      set(annotatedFileId$, uploaded.id);
    },
  );
}

function createAttachmentAnnotationSignals(args: {
  readonly filename: string;
  readonly fileInfo$: Computed<Promise<AttachmentFileInfo | null>>;
  readonly initialAnnotations?: ImageAnnotation;
  readonly initialAnnotatedFileId?: string;
}) {
  const internalAnnotations$ = state<ImageAnnotation | null>(
    args.initialAnnotations ?? null,
  );
  // A derivative is a fact about this exact annotation version, not a request
  // status. Restored marks without a copy have no operation until reconciliation
  // actually starts one.
  const internalAnnotatedFileId$ = state<string | null>(
    isAnnotationMeaningful(args.initialAnnotations ?? null)
      ? (args.initialAnnotatedFileId ?? null)
      : null,
  );
  const resetUploadSignal$ = resetSignal();
  // The copy being produced for the current marks. The editor is closed while
  // it runs, so the chip is the only place it can show — and the only place a
  // failed one can be retried, since send stays blocked until it exists.
  const internalAnnotatedCopy$ = state<Promise<void>>(Promise.resolve());

  const annotations$ = computed((get) => {
    return get(internalAnnotations$);
  });
  const annotatedCopy$ = computed((get) => {
    return get(internalAnnotatedCopy$);
  });
  const annotatedFileId$ = computed((get) => {
    return get(internalAnnotatedFileId$);
  });
  const annotationReady$ = computed((get): boolean => {
    return (
      !isAnnotationMeaningful(get(internalAnnotations$)) ||
      get(internalAnnotatedFileId$) !== null
    );
  });

  const uploadAnnotatedCopy$ = createUploadAnnotatedCopy(
    args,
    internalAnnotatedFileId$,
  );

  const setAnnotations$ = command(
    (
      { set },
      annotations: ImageAnnotation | null,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      parentSignal.throwIfAborted();
      const signal = set(resetUploadSignal$, parentSignal);
      set(internalAnnotations$, annotations);
      set(internalAnnotatedFileId$, null);
      if (!annotations || !isAnnotationMeaningful(annotations)) {
        set(internalAnnotatedCopy$, Promise.resolve());
        return Promise.resolve();
      }
      const operation = set(uploadAnnotatedCopy$, annotations, signal);
      set(internalAnnotatedCopy$, operation);
      return operation;
    },
  );

  const confirmAnnotations$ = command(
    ({ set }, annotations: ImageAnnotation | null, signal: AbortSignal) => {
      return set(setAnnotations$, annotations, signal);
    },
  );
  const prepareAnnotatedCopy$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const annotations = get(internalAnnotations$);
      if (
        !annotations ||
        !isAnnotationMeaningful(annotations) ||
        get(internalAnnotatedFileId$) !== null
      ) {
        return;
      }
      await set(setAnnotations$, annotations, signal);
    },
  );

  const cancelAnnotationUpload$ = command(({ set }) => {
    set(resetUploadSignal$);
  });

  return {
    annotations$,
    annotatedFileId$,
    annotatedCopy$,
    annotationReady$,
    confirmAnnotations$,
    prepareAnnotatedCopy$,
    cancelAnnotationUpload$,
  };
}

interface ComposerAttachmentPreview extends AttachmentPreviewSignals {
  readonly url: string;
}

export interface ChatAttachment {
  /** Stable identity for this attachment inside its owning composer. */
  key: string;
  readonly source: "upload" | "restored";
  /** Persisted identity available synchronously for restored references. */
  readonly restoredFileId?: string;
  filename: string;
  contentType: string;
  /** Load state of the chip's image thumbnail, for image attachments. */
  imageLoad: ImageLoadSignals;
  /** Reactive file info (id + url) — loading while uploading, hasData when done. */
  fileInfo$: Computed<Promise<AttachmentFileInfo | null>>;
  /** Null while the source bytes are being fetched. */
  uploadPercent$: Computed<number | null>;
  preview$: Computed<Promise<ComposerAttachmentPreview | null>>;
  /** Whether the annotated derivative required by a send is available. */
  annotationReady$: Computed<boolean>;
  /** The latest attempt to produce that derivative; settled when none is due. */
  annotatedCopy$: Computed<Promise<void>>;
  /** Cancel the in-flight upload. Always safe to call (no-op if already completed). */
  cancel$: Command<void, []>;
  annotations$: Computed<ImageAnnotation | null>;
  annotatedFileId$: Computed<string | null>;
  confirmAnnotations$: Command<
    Promise<void>,
    [ImageAnnotation | null, AbortSignal]
  >;
  prepareAnnotatedCopy$: Command<Promise<void>, [AbortSignal]>;
  cancelAnnotationUpload$: Command<void, []>;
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

function createChatAttachment({ name, type }: Pick<File, "name" | "type">) {
  const contentType = inferUploadContentType({ name, type });
  const imageLoad = createImageLoadSignals();
  const resetSignal$ = resetSignal();
  const localPreview$ = state<ComposerAttachmentPreview | null>(null);
  const uploadedBytes$ = state(0);
  const uploadSize$ = state<number | null>(null);
  const internalUpload$ = state<Promise<AttachmentFileInfo | null>>(
    Promise.resolve(null),
  );
  const fileInfo$ = computed((get) => {
    return get(internalUpload$);
  });
  const annotation = createAttachmentAnnotationSignals({
    filename: name,
    fileInfo$,
  });
  const cancel$ = command(({ set }) => {
    set(resetSignal$);
    set(annotation.cancelAnnotationUpload$);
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
      const promise = set(
        uploadFileToStorage$,
        file,
        uploadedBytes$,
        false,
        signal,
      );
      const [result] = await Promise.allSettled([promise]);
      signal.throwIfAborted();
      if (result.status === "rejected") {
        localResource?.release();
        throw result.reason;
      }
      return result.value;
    },
  );

  const upload$ = command(
    ({ set }, source: AttachmentUploadSource, parent: AbortSignal) => {
      const signal = set(resetSignal$, parent);
      const promise = set(transfer$, source, signal);
      set(internalUpload$, promise);
      return promise;
    },
  );

  const attachment: ChatAttachment = {
    key: crypto.randomUUID(),
    source: "upload",
    filename: name,
    contentType,
    imageLoad,
    fileInfo$,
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
    ...annotation,
  };
  return { attachment, upload$ };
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

export interface DraftSignals {
  suggestionDirection$: Computed<SuggestionDirection | undefined>;
  reserveThreadIdentity$: Command<PendingThreadIdentity, [string]>;
  confirmThreadIdentity$: Command<void, [string]>;
  hasLocalInput$: Computed<boolean>;
  input$: Computed<string>;
  hasInput$: Computed<boolean>;
  readInput$: Command<string, []>;
  setInput$: Command<void, [string]>;
  appendInput$: Command<void, [string]>;
  prependComposerDraft$: Command<
    Promise<boolean> | undefined,
    [ChatThreadDraft, AbortSignal]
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
  generationTemplate$: Computed<GenerationTemplateRequest | undefined>;
  setGenerationTemplate$: Command<
    void,
    [GenerationTemplateRequest | undefined]
  >;
  attachments$: Computed<ChatAttachment[]>;
  usableAttachments$: Computed<Promise<ChatAttachment[]>>;
  attachmentUploadsReady$: Computed<Promise<boolean>>;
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
  voiceClipIds$: Computed<readonly string[]>;
  appendVoiceClip$: Command<void, [string]>;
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
  generationTemplate: GenerationTemplateRequest | undefined;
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
  readonly annotatedFileId?: string;
  readonly annotations?: ImageAnnotation;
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
  const annotation = createAttachmentAnnotationSignals({
    filename: persisted.filename,
    fileInfo$,
    ...(persisted.annotations
      ? { initialAnnotations: persisted.annotations }
      : {}),
    ...(persisted.annotatedFileId
      ? { initialAnnotatedFileId: persisted.annotatedFileId }
      : {}),
  });

  const cancel$ = command(({ set }) => {
    set(annotation.cancelAnnotationUpload$);
  });
  return {
    key: crypto.randomUUID(),
    source: "restored",
    restoredFileId: persisted.id,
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
    cancel$,
    ...annotation,
  };
}

/** Fixed id so repeated restores replace the toast instead of stacking. */
const UNAVAILABLE_ATTACHMENT_TOAST_ID = "chat-attachment-unavailable";

/**
 * Tells the user which attachments no longer resolve and returns the message so
 * a caller can reuse it to abort. Re-uploading is the only fix, so the copy
 * says that rather than offering a retry.
 */
function reportUnavailableAttachments(filenames: readonly string[]): string {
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
  return message;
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
  const readInput$ = command(({ get }) => {
    return get(internalInput$) ?? "";
  });
  const syncInput$ = command(({ get }, value: string) => {
    get(internalInputSyncTarget$)?.syncInput(value);
  });
  const syncUserMessage$ = command(
    ({ get }, value: UserMessageDocument | null) => {
      const target = get(internalInputSyncTarget$);
      if (!target) {
        return false;
      }
      target.syncUserMessage(value);
      return true;
    },
  );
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
  const appendInput$ = command(({ get, set }, value: string) => {
    const text = value.trim();
    if (!text) {
      return;
    }
    const base = get(internalInput$) ?? "";
    const separator = base.length > 0 && !base.endsWith(" ") ? " " : "";
    set(setInput$, `${base}${separator}${text}`);
  });
  return {
    suggestionDirection$: computed((get) => {
      return get(internalDirection$);
    }),
    setSuggestionDirection$: command(
      ({ set }, direction: SuggestionDirection | undefined) => {
        set(internalDirection$, direction);
      },
    ),
    hasLocalInput$,
    input$,
    hasInput$,
    readInput$,
    setInput$,
    appendInput$,
    setInputSyncTarget$,
    syncUserMessage$,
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
 * Makes restored attachments usable, in two passes.
 *
 * Drops the ones whose artifact no longer resolves for this account. Leaving
 * them in place strands the composer: the chip waits on a file it can never
 * load and every send is rejected, so removing them and saying so is the only
 * state the user can act on.
 *
 * Then rebuilds any annotated copy the draft is missing. Both restore paths —
 * `seed$` on page load and `restoreAttachments$` on paste — end here, and an
 * attachment with meaningful marks but no copy is not sendable. The rebuild
 * starts a real operation rather than treating that missing resource fact as
 * an upload already in progress.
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

      // The annotated copy is what the model reads, so a restored draft only
      // still means what the user drew once it exists. Awaited rather than
      // left running: both callers use the result solely to decide whether to
      // re-save, and that save should land after the copy exists rather than
      // persisting the same marks-without-copy shape again.
      // Wait for every copy before the caller saves, even when one fails. A
      // fail-fast aggregate would persist before successful siblings install
      // their file IDs. Individual operation promises still retain rejection.
      const rebuilt = await Promise.allSettled(
        candidates
          .filter((attachment) => {
            return (
              currentAttachments.includes(attachment) &&
              !unavailable.includes(attachment) &&
              get(attachment.annotatedFileId$) === null
            );
          })
          .map((attachment) => {
            return set(attachment.prepareAnnotatedCopy$, signal);
          }),
      );
      signal.throwIfAborted();
      for (const result of rebuilt) {
        if (result.status === "rejected") {
          throw result.reason;
        }
      }
      return unavailable.length > 0;
    },
  );
}

function createDraftLifecycleSignals({
  draftInput,
  draftDocument,
  internalGenerationTemplate$,
  internalAttachments$,
  internalVoiceClipIds$,
  internalDragOver$,
  reconcileRestoredAttachments$,
}: {
  draftInput: ReturnType<typeof createDraftInputSignals>;
  draftDocument: ReturnType<typeof createDraftDocumentSignals>;
  internalGenerationTemplate$: State<GenerationTemplateRequest | undefined>;
  internalAttachments$: State<ChatAttachment[]>;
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
    set(internalGenerationTemplate$, undefined);
    const attachments = get(internalAttachments$);
    for (const attachment of attachments) {
      set(attachment.cancel$);
    }
    if (attachments.length > 0) {
      set(internalAttachments$, []);
    }
    if (get(internalVoiceClipIds$).length > 0) {
      set(internalVoiceClipIds$, []);
    }
    set(internalDragOver$, false);
  });

  const seed$ = command(
    ({ set }, value: DraftSeed, signal: AbortSignal): Promise<boolean> => {
      signal.throwIfAborted();
      set(draftDocument.setEditorDocument$, null);
      set(internalGenerationTemplate$, value.generationTemplate);
      set(internalAttachments$, value.attachments);
      set(
        internalVoiceClipIds$,
        value.userMessage ? userMessageVoiceClipIds(value.userMessage) : [],
      );
      set(draftInput.setInput$, value.content);
      set(draftInput.setSuggestionDirection$, value.suggestionDirection);
      set(draftDocument.setRestoredUserMessage$, value.userMessage);
      if (
        value.userMessage &&
        set(draftInput.syncUserMessage$, value.userMessage)
      ) {
        set(draftDocument.takeRestoredUserMessage$);
      }
      return set(reconcileRestoredAttachments$, value.attachments, signal);
    },
  );

  return { clear$, seed$ };
}

function mergeComposerDraftDocument(
  localDocument: UserMessageDocument,
  restored: RestoredDraftState,
): UserMessageDocument | null {
  const remoteDocument: UserMessageDocument | null =
    restored.userMessage ??
    (restored.content.length > 0
      ? {
          version: 1,
          parts: [{ type: "text", text: restored.content }],
        }
      : null);
  if (remoteDocument) {
    return prependMessageDocument(localDocument, remoteDocument);
  }
  return restored.attachments.length > 0 ? localDocument : null;
}

function createComposerDraftPrepend(
  {
    draftInput,
    draftDocument,
    internalGenerationTemplate$,
    internalAttachments$,
    internalVoiceClipIds$,
    seed$,
  }: {
    draftInput: ReturnType<typeof createDraftInputSignals>;
    draftDocument: ReturnType<typeof createDraftDocumentSignals>;
    internalGenerationTemplate$: State<GenerationTemplateRequest | undefined>;
    internalAttachments$: State<ChatAttachment[]>;
    internalVoiceClipIds$: State<readonly string[]>;
    clear$: Command<void, []>;
    seed$: Command<Promise<boolean>, [DraftSeed, AbortSignal]>;
  },
  composerDraftHandoffState$: State<{
    readonly needsRemoteMerge: boolean;
  } | null>,
) {
  return command(
    ({ get, set }, value: ChatThreadDraft, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!value.draftUserMessage) {
        throw new Error("Missing suggestion composer document");
      }
      const voiceClipIds = get(internalVoiceClipIds$);
      const hadLocalDraft =
        get(draftInput.hasLocalInput$) ||
        get(internalGenerationTemplate$) !== undefined ||
        get(internalAttachments$).length > 0 ||
        voiceClipIds.length > 0;
      const current =
        set(draftDocument.readEditorDocument$)?.toMessageDocument({
          selectedTemplate: get(internalGenerationTemplate$),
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
          generationTemplate: get(internalGenerationTemplate$),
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

function createComposerDraftReconcile(
  internalAttachments$: State<ChatAttachment[]>,
  reconcileRestoredAttachments$: Command<
    Promise<boolean>,
    [readonly ChatAttachment[], AbortSignal]
  >,
) {
  return command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    return set(
      reconcileRestoredAttachments$,
      get(internalAttachments$),
      signal,
    );
  });
}

function createComposerDraftHandoffSignals({
  draftInput,
  draftDocument,
  internalGenerationTemplate$,
  internalAttachments$,
  internalVoiceClipIds$,
  clear$,
  seed$,
  reconcileRestoredAttachments$,
}: {
  draftInput: ReturnType<typeof createDraftInputSignals>;
  draftDocument: ReturnType<typeof createDraftDocumentSignals>;
  internalGenerationTemplate$: State<GenerationTemplateRequest | undefined>;
  internalAttachments$: State<ChatAttachment[]>;
  internalVoiceClipIds$: State<readonly string[]>;
  clear$: Command<void, []>;
  seed$: Command<Promise<boolean>, [DraftSeed, AbortSignal]>;
  reconcileRestoredAttachments$: Command<
    Promise<boolean>,
    [readonly ChatAttachment[], AbortSignal]
  >;
}) {
  const reconcileComposerDraft$ = createComposerDraftReconcile(
    internalAttachments$,
    reconcileRestoredAttachments$,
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
      internalGenerationTemplate$,
      internalAttachments$,
      internalVoiceClipIds$,
      clear$,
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
        const mergedDocument = mergeComposerDraftDocument(
          localDocument,
          restored,
        );
        const mergedContent = mergedDocument
          ? messageDocumentToPrompt(mergedDocument)
          : null;
        if (mergedDocument && mergedContent !== null) {
          await set(
            seed$,
            {
              suggestionDirection: get(draftInput.suggestionDirection$),
              content: mergedContent,
              userMessage: mergedDocument,
              generationTemplate: get(internalGenerationTemplate$),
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

function createDraftVoiceClipSignals() {
  const internalVoiceClipIds$ = state<readonly string[]>([]);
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
  const appendVoiceClip$ = command(({ set }, fileId: string) => {
    set(appendVoiceClips$, [fileId]);
  });
  const clearVoiceClips$ = command(({ get, set }) => {
    if (get(internalVoiceClipIds$).length > 0) {
      set(internalVoiceClipIds$, []);
    }
  });
  return {
    internalVoiceClipIds$,
    signals: {
      voiceClipIds$,
      appendVoiceClip$,
      appendVoiceClips$,
      clearVoiceClips$,
    },
  };
}

function createDraftAttachmentSignals() {
  const internalAttachments$ = state<ChatAttachment[]>([]);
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
    return attachments.filter((_attachment, index) => {
      const info = infos[index];
      return info?.status === "fulfilled" && info.value !== null;
    });
  });
  const attachmentUploadsReady$ = computed(async (get): Promise<boolean> => {
    return (await get(usableAttachments$)).every((attachment) => {
      return get(attachment.annotationReady$);
    });
  });
  const removeAttachment$ = command(({ set }, attachment: ChatAttachment) => {
    set(attachment.cancel$);
    set(internalAttachments$, (prev) => {
      return prev.filter((a) => {
        return a !== attachment;
      });
    });
  });
  const uploadAttachment$ = command(
    async ({ set }, source: AttachmentUploadSource, signal: AbortSignal) => {
      const { attachment, upload$ } = createChatAttachment(source);
      const upload = set(upload$, source, signal);
      set(internalAttachments$, (prev) => {
        return [...prev, attachment];
      });
      if (!("loadFile" in source)) {
        await upload;
        signal.throwIfAborted();
        return;
      }
      const [result] = await Promise.allSettled([upload]);
      signal.throwIfAborted();
      if (result.status === "rejected" || result.value === null) {
        set(removeAttachment$, attachment);
      }
      if (result.status === "rejected") {
        throw result.reason;
      }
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
    internalAttachments$,
    reconcileRestoredAttachments$,
    signals: {
      attachments$,
      usableAttachments$,
      attachmentUploadsReady$,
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
  const internalGenerationTemplate$ = state<
    GenerationTemplateRequest | undefined
  >(undefined);
  const draftAttachments = createDraftAttachmentSignals();
  const voiceClips = createDraftVoiceClipSignals();
  const internalDragOver$ = state(false);

  const generationTemplate$ = computed((get) => {
    return get(internalGenerationTemplate$);
  });
  const setGenerationTemplate$ = command(
    ({ set }, value: GenerationTemplateRequest | undefined) => {
      set(internalGenerationTemplate$, value);
    },
  );

  const dragOver$ = computed((get) => {
    return get(internalDragOver$);
  });
  const setDragOver$ = command(({ set }, value: boolean) => {
    set(internalDragOver$, value);
  });

  const { clear$, seed$ } = createDraftLifecycleSignals({
    draftInput,
    draftDocument,
    internalGenerationTemplate$,
    internalAttachments$: draftAttachments.internalAttachments$,
    internalVoiceClipIds$: voiceClips.internalVoiceClipIds$,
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
    internalGenerationTemplate$,
    internalAttachments$: draftAttachments.internalAttachments$,
    internalVoiceClipIds$: voiceClips.internalVoiceClipIds$,
    clear$,
    seed$,
    reconcileRestoredAttachments$:
      draftAttachments.reconcileRestoredAttachments$,
  });

  return {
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
    generationTemplate$,
    setGenerationTemplate$,
    ...draftAttachments.signals,
    ...voiceClips.signals,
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
