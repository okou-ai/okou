import { command, computed, state } from "ccstate";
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
import { pageVersion$ } from "./page-signal.ts";

const log = logger("okou-attachment-download");

type AttachmentDownload = {
  readonly filename: string;
  readonly url: string;
  readonly onProgress?: DownloadProgress;
};

// Transfer measurements belong to the page and are released when each read ends.
const transferProgressState$ = computed((get) => {
  get(pageVersion$);
  return state<
    ReadonlyMap<
      object,
      { readonly url: string; readonly percent: number | null }
    >
  >(new Map());
});

export const attachmentDownloadProgress$ = computed((get) => {
  const transfers = get(get(transferProgressState$));
  return new Map(
    Array.from(transfers.values(), ({ url, percent }) => {
      return [url, percent] as const;
    }),
  );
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
    // New App -> old API: missing public-files routes retain the existing
    // single-resource path. Remove once the old API is neither serving nor
    // retained for production rollback (follow-up #55493).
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
              params: { publicSlug: siteUrl.hostname.split(".")[0] },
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
              params: { publicSlug: siteUrl.hostname.split(".")[0] },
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

function memberUrl(
  file: HostedSiteFilesResponse["files"][number],
  baseUrl: string,
) {
  const url = new URL(file.downloadUrl);
  // Retain delivery-host reads for supported API rollback targets that still
  // return server-only storage URLs. Current lists always issue hosted grants.
  // Remove when that API is neither serving nor retained for rollback (#55493).
  return isHostedSiteUrl(file.downloadUrl) &&
    /^\/\.okou\/download\/[a-f0-9]{48}$/u.test(url.pathname)
    ? file.downloadUrl
    : new URL(file.path, baseUrl).href;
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
    onProgress,
  }: {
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
    const response = await read(memberUrl(selected, resourceUrl), signal);
    if (!response.ok) {
      throw new Error("Hosted download member is unavailable");
    }
    const blob = await readDownloadBlob(
      response,
      { size: selected.size, onProgress },
      signal,
    );
    signal.throwIfAborted();
    triggerBlobDownload(blob, filename, signal);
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
          deliveryUrl: memberUrl(file, resourceUrl),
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
  triggerBlobDownload(
    new Blob(chunks as BlobPart[], { type: "application/zip" }),
    `${site.publicSlug}.zip`,
    signal,
  );
}

const downloadHostedPublication$ = command(
  async (
    { set },
    args: {
      readonly attachment: AttachmentDownload;
      readonly resourceUrl: string;
      readonly siteUrl: URL | null;
      readonly audience: "app" | "public";
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const attempt = await settle(
      (async (): Promise<boolean | null> => {
        const site = await set(
          hostedPublication$,
          args.attachment,
          args.siteUrl,
          args.audience,
          signal,
        );
        if (!site) {
          return null;
        }
        // A supported older API may still return a storage-only single member.
        // Managed references already have a native attachment URL for that case.
        // Remove when that API is neither serving nor retained for rollback (#55493).
        const onlyFile = site.files.length === 1 ? site.files[0] : undefined;
        if (
          onlyFile &&
          parseArtifactReference(args.attachment.url, location.origin) &&
          !/^\/\.okou\/download\/[a-f0-9]{48}$/u.test(
            new URL(onlyFile.downloadUrl).pathname,
          )
        ) {
          return null;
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
            return [memberUrl(file, resourceUrl), file.path];
          }),
        );
        // Concurrent readers share the same in-flight reauthorization.
        let renewal: Promise<void> | undefined;
        const read = async (
          url: string | URL,
          owner: AbortSignal,
        ): Promise<Response> => {
          if (
            current.downloadExpiresAt &&
            Date.parse(current.downloadExpiresAt) <= now() + 30_000
          ) {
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
            memberUrl(file, resourceUrl),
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
            resourceUrl,
            read,
          },
          signal,
        );
        return true;
      })(),
      signal,
    );
    if (attempt.ok && attempt.value === null) {
      return false;
    }
    if (!attempt.ok) {
      // Signed URLs and provider errors must not enter diagnostics.
      log.error("Hosted publication download failed");
    }
    if (!attempt.ok || !attempt.value) {
      toast.error(
        i18n.t(($) => {
          return $.artifacts.toasts.downloadFailed;
        }),
      );
    }
    return true;
  },
);

/**
 * Authorize each download independently of its preview. Signed attachments
 * use browser delivery; unmanaged URLs retain the CORS-readable blob path.
 */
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
    if (
      (hosted || siteUrl) &&
      (await set(
        downloadHostedPublication$,
        { attachment, resourceUrl, siteUrl, audience },
        signal,
      ))
    ) {
      return;
    }
    await downloadAttachmentUrl(
      source.kind === "managed" ? source.downloadUrl : resourceUrl,
      attachment.filename,
      source.kind === "managed" ||
        (audience === "app" &&
          classifyChatAttachment({
            filename: attachment.filename,
            url: resourceUrl,
          }) === "file")
        ? "native"
        : "blob",
      attachment.onProgress,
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
    const progress$ = get(transferProgressState$);
    const transfer = {};
    return await set(
      performAttachmentDownload$,
      {
        ...attachment,
        onProgress: (percent) => {
          signal.throwIfAborted();
          set(progress$, (current) => {
            if (current.get(transfer)?.percent === percent) {
              return current;
            }
            return new Map(current).set(transfer, {
              url: attachment.url,
              percent,
            });
          });
        },
      },
      audience,
      signal,
    ).finally(() => {
      set(progress$, (current) => {
        const remaining = new Map(current);
        remaining.delete(transfer);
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
