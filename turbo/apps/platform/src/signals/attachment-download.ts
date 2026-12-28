import type { DesktopMenuChoice } from "../lib/desktop-menu.ts";
import { hostedSiteLabel } from "@okouai/core/hosted-site-preview";
import { command, computed, state, type Computed } from "ccstate";
import {
  readDownloadBlob,
  type DownloadProgress,
} from "@okouai/core/download-progress";
import { artifactDownloadsContract } from "@okouai/api-contracts/client/artifact-downloads";
import { hostContract } from "@okouai/api-contracts/client/host";
import { isHostedSiteDocument } from "@okouai/api-contracts/validators/host";
import type { HostedSiteFilesResponse } from "@okouai/api-contracts/contracts/host";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { toast } from "@okouai/ui/components/ui/sonner";
import { accept } from "../lib/accept.ts";
import { writeHostedPublicationZip } from "@okouai/core/hosted-publication-zip";
import { fetchResource } from "../lib/resource-fetch.ts";
import { now } from "../lib/time.ts";
import { authenticatedWebFile } from "../lib/message-url.ts";
import {
  downloadAttachmentUrl,
  fetchBlobForDownload,
  triggerBlobDownload,
} from "../views/okou-page/attachment-url.ts";
import { i18n } from "../i18n/index.ts";
import { apiClient$ } from "./api-client.ts";
import {
  classifyChatAttachment,
  isHostedSiteUrl,
} from "./chat-page/parse-body-blocks.ts";
import { attachmentDownloadSource$ } from "./attachment-download-source.ts";
import { openSettingsBillingPlansDialog$ } from "./okou-page/settings/settings-dialog.ts";
import { passArtifactPaywall$ } from "./okou-page/artifact-paywall.ts";
import { logger } from "./log.ts";
import { settle } from "./utils.ts";
import { saveAttachmentBlob$ } from "./attachment-lifetime.ts";

const log = logger("okou-attachment-download");

type AttachmentDownload = {
  readonly filename: string;
  readonly url: string;
  readonly onProgress?: DownloadProgress;
  readonly desktop?: DesktopMenuChoice;
};

type TransferProgress = Computed<number | null>;

// Each transfer removes its own measurement when its read ends.
const transfers$ = state<ReadonlyMap<TransferProgress, string>>(new Map());

export const idleAttachmentProgress$ = computed((): number | null => {
  return null;
});

// Only registration and removal change this index. Each transfer publishes
// measurements independently, even for overlapping reads of the same URL.
export const attachmentDownloadProgress$ = computed<
  ReadonlyMap<string, TransferProgress>
>((get) => {
  const byUrl = new Map<string, TransferProgress>();
  // Insertion order gives the most recently registered live transfer priority.
  for (const [progress$, url] of get(transfers$)) {
    byUrl.set(url, progress$);
  }
  return byUrl;
});

function hostedPublicationUrl(url: string): URL | null {
  if (!isHostedSiteUrl(url)) {
    return null;
  }
  const parsed = new URL(url);
  if (parsed.username || parsed.password || parsed.port) {
    return null;
  }
  return parsed;
}

const hostedPublication$ = command(
  async (
    { get },
    attachment: AttachmentDownload,
    siteUrl: URL | null,
    audience: "app" | "public",
    signal: AbortSignal,
  ): Promise<HostedSiteFilesResponse | null> => {
    const reference = parseArtifactReference(attachment.url, location.origin);
    const client = get(apiClient$);
    if (reference) {
      const params = { reference: `${reference.hash}${reference.extension}` };
      if (audience === "app") {
        const response = await accept(
          client(artifactDownloadsContract).files({
            params,
            fetchOptions: { signal, cache: "no-store" },
          }),
          [200, 401, 403, 404],
          signal,
          { showErrorToast: false },
        );
        if (response.status === 200) {
          return response.body;
        }
      }
      const response = await accept(
        client(artifactDownloadsContract, {
          getToken: () => {
            return Promise.resolve(null);
          },
        }).publicFiles({ params, fetchOptions: { signal, cache: "no-store" } }),
        [200, 404],
        signal,
        { showErrorToast: false },
      );
      return response.status === 200 ? response.body : null;
    }
    const response = siteUrl
      ? audience === "app"
        ? await accept(
            client(hostContract).files({
              params: { publicSlug: hostedSiteLabel(siteUrl.hostname) },
              query: { hostname: siteUrl.hostname },
              fetchOptions: { signal, cache: "no-store" },
            }),
            [200, 401, 403, 404],
            signal,
            { showErrorToast: false },
          )
        : await accept(
            client(hostContract, {
              getToken: () => {
                return Promise.resolve(null);
              },
            }).publicFiles({
              params: { publicSlug: hostedSiteLabel(siteUrl.hostname) },
              query: { hostname: siteUrl.hostname },
              fetchOptions: { signal, cache: "no-store" },
            }),
            [200, 404],
            signal,
            { showErrorToast: false },
          )
      : null;
    signal.throwIfAborted();
    return response?.status === 200 ? response.body : null;
  },
);

function memberUrl(file: HostedSiteFilesResponse["files"][number]) {
  const url = new URL(file.downloadUrl);
  if (
    !isHostedSiteUrl(file.downloadUrl) ||
    !/^\/\.okou\/download\/[a-f0-9]{48}$/u.test(url.pathname)
  ) {
    throw new Error("Hosted download member has no controlled delivery URL");
  }
  return file.downloadUrl;
}

function samePublication(
  left: HostedSiteFilesResponse,
  right: HostedSiteFilesResponse,
) {
  const members = new Map(
    right.files.map((file) => {
      return [file.path, file];
    }),
  );
  return (
    left.siteId === right.siteId &&
    left.deploymentId === right.deploymentId &&
    left.files.length === right.files.length &&
    left.files.every((file) => {
      const other = members.get(file.path);
      return (
        other?.sha256 === file.sha256 &&
        other.size === file.size &&
        other.contentType === file.contentType
      );
    })
  );
}

function requestedHostedMember(
  site: HostedSiteFilesResponse,
  siteUrl: URL | null,
) {
  // Delivery decodes paths and removes empty segments; /image/ and /%69mage
  // can both identify an extensionless non-HTML member.
  const path = siteUrl
    ? `/${decodeURIComponent(siteUrl.pathname).split("/").filter(Boolean).join("/")}`
    : null;
  const file = site.files.find((member) => {
    return member.path === path;
  });
  if (
    path &&
    !file &&
    ((/\.[A-Za-z0-9]+$/u.test(path) && !/\.html?$/iu.test(path)) ||
      path.startsWith("/assets/"))
  ) {
    throw new Error("Requested hosted file is unavailable");
  }
  return file;
}

async function saveHostedPublication(
  {
    site,
    requestedFile,
    filename,
    resourceUrl,
    read,
    save,
    onProgress,
  }: {
    readonly save: (blob: Blob, filename: string) => void;
    readonly site: HostedSiteFilesResponse;
    readonly requestedFile:
      HostedSiteFilesResponse["files"][number] | undefined;
    readonly filename: string;
    readonly resourceUrl: string;
    readonly onProgress: DownloadProgress | undefined;
    readonly read: (url: string | URL, owner: AbortSignal) => Promise<Response>;
  },
  signal: AbortSignal,
) {
  const selected =
    requestedFile && !isHostedSiteDocument(requestedFile)
      ? requestedFile
      : site.files.length === 1
        ? site.files[0]
        : undefined;
  if (selected) {
    const response = await read(memberUrl(selected), signal);
    if (!response.ok) {
      throw new Error("Hosted download member is unavailable");
    }
    const blob = await readDownloadBlob(
      response,
      { size: selected.size, onProgress },
      signal,
    );
    signal.throwIfAborted();
    save(blob, filename);
    return;
  }
  if (site.files.length === 0) {
    throw new Error("Hosted publication is empty");
  }
  const chunks: Uint8Array[] = [];
  const complete = await writeHostedPublicationZip(
    {
      members: site.files.map((file) => {
        return {
          ...file,
          deliveryUrl: memberUrl(file),
        };
      }),
      baseUrl: resourceUrl,
      read,
      onProgress,
      write: (chunk) => {
        chunks.push(chunk);
      },
    },
    signal,
  );
  if (!complete) {
    throw new Error("Hosted download member is unavailable");
  }
  save(
    new Blob(chunks as BlobPart[], { type: "application/zip" }),
    `${site.publicSlug}.zip`,
  );
}

const downloadHostedPublication$ = command(
  async (
    { set },
    args: {
      readonly save: (blob: Blob, filename: string) => void;
      readonly attachment: AttachmentDownload;
      readonly resourceUrl: string;
      readonly siteUrl: URL | null;
      readonly audience: "app" | "public";
    },
    signal: AbortSignal,
  ): Promise<void> => {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const attempt = await settle(
      (async () => {
        const site = await set(
          hostedPublication$,
          args.attachment,
          args.siteUrl,
          args.audience,
          signal,
        );
        if (!site) {
          throw new Error("Hosted publication is unavailable");
        }

        const requestedFile = requestedHostedMember(site, args.siteUrl);

        const publicationUrl = site.artifactUrl
          ? hostedPublicationUrl(site.artifactUrl)
          : null;
        // Pin public aliases to the listed deployment. Private references and
        // shared aliases retain their authorized delivery URL.
        const resourceUrl =
          args.siteUrl &&
          publicationUrl?.hostname.startsWith(`dpl-${site.deploymentId}.`)
            ? publicationUrl.href
            : args.resourceUrl;
        let current = site;
        let members = new Map(
          current.files.map((file) => {
            return [file.path, file];
          }),
        );
        const originalPaths = new Map(
          site.files.map((file) => {
            return [memberUrl(file), file.path];
          }),
        );
        // Concurrent readers share the same in-flight reauthorization.
        let renewal: Promise<void> | undefined;
        const read = async (
          url: string | URL,
          owner: AbortSignal,
        ): Promise<Response> => {
          if (Date.parse(current.downloadExpiresAt) <= now() + 30_000) {
            renewal ??= (async () => {
              const renewed = await set(
                hostedPublication$,
                args.attachment,
                args.siteUrl,
                args.audience,
                owner,
              );
              if (!renewed || !samePublication(site, renewed)) {
                throw new Error(
                  "Hosted publication changed or is no longer available",
                );
              }
              current = renewed;
              members = new Map(
                current.files.map((file) => {
                  return [file.path, file];
                }),
              );
            })().finally(() => {
              renewal = undefined;
            });
            await renewal;
          }
          const path = originalPaths.get(String(url));
          const file = path ? members.get(path) : undefined;
          if (!file) {
            throw new Error("Hosted download member is unavailable");
          }
          return await fetchResource(
            memberUrl(file),
            { cache: "reload", mode: "cors" },
            owner,
          );
        };
        await saveHostedPublication(
          {
            site,
            requestedFile,
            filename: args.attachment.filename,
            onProgress: args.attachment.onProgress,
            save: args.save,
            resourceUrl,
            read,
          },
          signal,
        );
      })(),
      signal,
    );
    if (!attempt.ok) {
      // Signed URLs and provider errors must not enter diagnostics.
      log.error("Hosted publication download failed");
      toast.error(
        i18n.t(($) => {
          return $.artifacts.toasts.downloadFailed;
        }),
      );
    }
  },
);

/**
 * Authorize each download independently of its preview. Signed attachments
 * use browser delivery; unmanaged URLs retain the CORS-readable blob path.
 */
// Decode the authorized original. Copying the displayed element would
// include the temporary URL in HTML and may copy only a thumbnail.
async function clipboardImage(url: string, signal: AbortSignal) {
  // The preview's cached image response may not be readable by a CORS fetch.
  const blob = await fetchBlobForDownload(url, undefined, signal);
  if (!blob) {
    return;
  }
  const bitmap = await createImageBitmap(blob);
  const canvas = new OffscreenCanvas(bitmap.width, bitmap.height);
  const context = canvas.getContext("2d");
  context?.drawImage(bitmap, 0, 0);
  bitmap.close();
  if (!context) {
    return;
  }
  const png = await canvas.convertToBlob({ type: "image/png" });
  return new Uint8Array(await png.arrayBuffer());
}

const performAttachmentDownload$ = command(
  async (
    { set },
    attachment: AttachmentDownload,
    audience: "app" | "public",
    signal: AbortSignal,
  ): Promise<void | { readonly kind: "unavailable" }> => {
    if (
      audience === "app" &&
      !authenticatedWebFile(attachment.url) &&
      !(await set(passArtifactPaywall$, "artifact_download", signal))
    ) {
      return;
    }
    const source = await set(
      attachmentDownloadSource$,
      attachment.url,
      audience,
      signal,
    );
    if (source.kind === "unavailable") {
      if (audience === "public") {
        return source;
      }
      signal.throwIfAborted();
      toast.info(
        i18n.t(($) => {
          return $.artifacts.toasts.attachmentUnavailable;
        }),
      );
      return;
    }
    if (source.kind === "paywalled") {
      await set(openSettingsBillingPlansDialog$, "artifact_download", signal);
      return;
    }
    const { resourceUrl, hosted } = source;
    const siteUrl =
      hostedPublicationUrl(attachment.url) ?? hostedPublicationUrl(resourceUrl);
    // The view owns the fetch. Once the browser takes the file, its bytes
    // must stay available after the panel closes. Use the page at handoff.
    const save = (blob: Blob, filename: string) => {
      if (audience === "app") {
        set(saveAttachmentBlob$, blob, filename);
      } else {
        triggerBlobDownload(blob, filename, signal);
      }
    };
    if (hosted || siteUrl) {
      await set(
        downloadHostedPublication$,
        { attachment, resourceUrl, siteUrl, audience, save },
        signal,
      );
      return;
    }
    const downloadUrl =
      source.kind === "managed" ? source.downloadUrl : resourceUrl;
    if (attachment.desktop?.deliver) {
      const data =
        attachment.desktop.action === "copyImage"
          ? await clipboardImage(resourceUrl, signal)
          : downloadUrl;
      signal.throwIfAborted();
      if (!data || !(await attachment.desktop.deliver(data))) {
        toast.error(
          i18n.t(($) => {
            return $.artifacts.toasts.downloadFailed;
          }),
        );
      }
      return;
    }
    await downloadAttachmentUrl(
      downloadUrl,
      attachment.filename,
      source.kind === "managed" ||
        (audience === "app" &&
          classifyChatAttachment({
            filename: attachment.filename,
            url: resourceUrl,
          }) === "file")
        ? "native"
        : "blob",
      { onProgress: attachment.onProgress, save },
      signal,
    );
  },
);

export const downloadAttachmentContent$ = command(
  async (
    { get, set },
    attachment: Omit<AttachmentDownload, "onProgress">,
    audience: "app" | "public",
    signal: AbortSignal,
  ) => {
    const percent$ = state<number | null>(null);
    const progress$ = computed((get) => {
      return get(percent$);
    });
    return await set(
      performAttachmentDownload$,
      {
        ...attachment,
        onProgress: (percent) => {
          signal.throwIfAborted();
          set(percent$, percent);
          const transfers = get(transfers$);
          if (!transfers.has(progress$)) {
            set(transfers$, new Map(transfers).set(progress$, attachment.url));
          }
        },
      },
      audience,
      signal,
    ).finally(() => {
      set(transfers$, (current) => {
        if (!current.has(progress$)) {
          return current;
        }
        const remaining = new Map(current);
        remaining.delete(progress$);
        return remaining;
      });
    });
  },
);

export const downloadAttachment$ = command(
  async (
    { set },
    attachment: AttachmentDownload,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(downloadAttachmentContent$, attachment, "app", signal);
  },
);
