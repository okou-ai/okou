import { command } from "ccstate";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import type { DownloadFallbackFrom } from "@okouai/api-contracts/contracts/artifact-references";
import type { ClientInferResponses } from "@okouai/api-contracts/client/types";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../i18n/index.ts";
import { accept } from "../lib/accept.ts";
import { publicAttachmentUrl } from "../views/okou-page/attachment-url.ts";
import { apiClient$, type ApiClientFactory } from "./api-client.ts";
import { clerk$ } from "./auth.ts";
import { authenticatedWebFile } from "../lib/message-url.ts";

type AttachmentDownloadSource = (
  | {
      readonly kind: "managed";
      readonly resourceUrl: string;
      readonly downloadUrl: string;
      readonly hosted: boolean;
    }
  | {
      readonly kind: "paywalled";
      readonly resourceUrl: string;
      readonly hosted: boolean;
    }
  | {
      readonly kind: "unmanaged";
      readonly resourceUrl: string;
      readonly hosted: false;
    }
) & {
  readonly artifact?: {
    readonly filename: string;
    readonly contentType: string;
  };
};

type PublicUrl = typeof artifactReferencesContract.publicUrl;
type PublicReference = {
  readonly kind: "public-reference";
  readonly params: { readonly reference: string };
  readonly managedLookup: DownloadFallbackFrom;
};

/** Resolve on every action, under its cancellation and current access. */
const lookupAttachmentSource$ = command(
  async (
    { get },
    inputUrl: string,
    audience: "app" | "public",
    signal: AbortSignal,
  ): Promise<AttachmentDownloadSource | PublicReference> => {
    const url = publicAttachmentUrl(inputUrl);
    const reference = parseArtifactReference(url, location.origin);
    if (reference) {
      const params = { reference: `${reference.hash}${reference.extension}` };
      const clerk = await get(clerk$);
      signal.throwIfAborted();
      let managedLookup: DownloadFallbackFrom = "anonymous";
      if (clerk.user) {
        const result = await accept(
          get(apiClient$)(artifactReferencesContract).resolve({
            params,
            fetchOptions: { signal, cache: "no-store" },
          }),
          [200, 401, 403, 404],
          signal,
          { showErrorToast: false },
        );
        if (result.status === 200) {
          const { filename, contentType } = result.body;
          const artifact = { filename, contentType };
          if (result.body.downloadAllowed === false && audience === "app") {
            return {
              kind: "paywalled",
              resourceUrl: result.body.url,
              artifact,
              hosted: result.body.target.kind === "html",
            };
          }
          if (result.body.downloadAllowed !== false) {
            return {
              kind: "managed",
              resourceUrl: result.body.url,
              artifact,
              downloadUrl: result.body.downloadUrl,
              hosted: result.body.target.kind === "html",
            };
          }
          managedLookup = "download_restricted";
        } else {
          managedLookup = `${result.status}`;
        }
      }
      return { kind: "public-reference", params, managedLookup };
    }
    const file = authenticatedWebFile(url);
    if (file) {
      const result = await accept(
        get(apiClient$)(webFilesContract).fileUrl({
          query: { file_id: file.id },
          fetchOptions: { signal, cache: "no-store" },
        }),
        [200],
        signal,
      );
      return {
        kind: "managed",
        resourceUrl: result.body.url,
        downloadUrl: result.body.downloadUrl,
        hosted: false,
      };
    }
    return { kind: "unmanaged", resourceUrl: url, hosted: false };
  },
);

// Resolve published references without the current workspace's credentials.
function publicAttachmentUrlResult<S extends 200 | 404>(
  client: ApiClientFactory,
  reference: PublicReference,
  accepted: S[],
  signal: AbortSignal,
  downloadFallbackFrom?: DownloadFallbackFrom,
) {
  return accept(
    client(artifactReferencesContract, {
      getToken: () => {
        return Promise.resolve(null);
      },
    }).publicUrl({
      params: reference.params,
      query: { downloadFallbackFrom },
      fetchOptions: { signal, cache: "no-store" },
    }),
    accepted,
    signal,
  );
}

function publicSource(
  body: Extract<ClientInferResponses<PublicUrl>, { status: 200 }>["body"],
): AttachmentDownloadSource {
  return {
    kind: "managed",
    resourceUrl: body.url,
    downloadUrl: body.downloadUrl,
    artifact: {
      filename: body.preview.filename,
      contentType: body.preview.contentType,
    },
    hosted: body.preview.contentType.split(";")[0].trim() === "text/html",
  };
}

// Exports and playback require a readable source and keep their error boundaries.
export const requiredAttachmentSource$ = command(
  async ({ get, set }, url: string, signal: AbortSignal) => {
    const source = await set(lookupAttachmentSource$, url, "app", signal);
    if (source.kind !== "public-reference") {
      return source;
    }
    const result = await publicAttachmentUrlResult(
      get(apiClient$),
      source,
      [200],
      signal,
    );
    return publicSource(result.body);
  },
);

export const attachmentDownloadSource$ = command(
  async (
    { get, set },
    url: string,
    audience: "app" | "public",
    signal: AbortSignal,
  ) => {
    const source = await set(lookupAttachmentSource$, url, audience, signal);
    if (source.kind !== "public-reference") {
      return source;
    }
    const result = await publicAttachmentUrlResult(
      get(apiClient$),
      source,
      [200, 404],
      signal,
      source.managedLookup,
    );
    signal.throwIfAborted();
    if (result.status === 404) {
      if (result.body?.error?.code !== "NOT_FOUND") {
        return await accept(Promise.resolve(result), [200], signal);
      }
      toast.info(
        i18n.t(($) => {
          return $.artifacts.toasts.attachmentUnavailable;
        }),
      );
      return { kind: "unavailable" } as const;
    }
    return publicSource(result.body);
  },
);
