import { command } from "ccstate";
import { createElement } from "react";
import { uuid } from "zod";
import { artifactDownloadsContract } from "@okouai/api-contracts/client/artifact-downloads";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { downloadAttachmentUrl } from "../views/okou-page/attachment-url.ts";
import { apiClient$ } from "./api-client.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { updatePage$ } from "./react-router.ts";
import { pathParams$ } from "./route.ts";

// Resume a browser download with the App's Clerk token when the API and
// the App have separate cookie scopes. Only the API selects the destination.
const resolveNavigation$ = command(async ({ get }, signal: AbortSignal) => {
  const params = get(pathParams$);
  const id = String(params?.fileId ?? "");
  const client = get(apiClient$);
  if (params?.source === "upload" && uuid().safeParse(id).success) {
    const result = await accept(
      client(webFilesContract).fileUrl({
        query: { file_id: id },
        fetchOptions: { signal, cache: "no-store" },
      }),
      [200, 401, 403, 404],
      signal,
      { showErrorToast: false },
    );
    return result.status === 200
      ? { url: result.body.downloadUrl, filename: "" }
      : null;
  }
  const ref = parseArtifactReference("/artifacts/" + id);
  if (params?.source !== "artifact" || !ref || ref.fragment) {
    return null;
  }
  const result = await accept(
    client(artifactDownloadsContract).download({
      params: { reference: id },
      fetchOptions: { signal, cache: "no-store" },
    }),
    [200, 401, 402, 403, 404],
    signal,
    { showErrorToast: false },
  );
  if (result.status === 402) {
    return "paywall";
  }
  return result.status === 200 && result.body.kind === "file"
    ? result.body
    : null;
});

export const setupAttachmentNavigation$ = command(
  async ({ set }, signal: AbortSignal) => {
    const file = await set(resolveNavigation$, signal);
    signal.throwIfAborted();
    const label =
      file === "paywall"
        ? i18n.t(($) => {
            return $.chat.billing.upgradeToPro;
          })
        : !file
          ? i18n.t(($) => {
              return $.artifacts.toasts.attachmentUnavailable;
            })
          : file.filename
            ? i18n.t(
                ($) => {
                  return $.artifacts.attachments.download;
                },
                { filename: file.filename },
              )
            : i18n.t(($) => {
                return $.artifacts.actions.download;
              });
    const href = file === "paywall" ? "/settings/billing" : location.pathname;
    set(
      updatePage$,
      createElement(
        "main",
        { className: "grid min-h-screen place-items-center" },
        file
          ? createElement(
              "a",
              { href, className: "text-primary underline" },
              label,
            )
          : label,
      ),
    );
    // Stylesheet readiness waits for animation frames, which can be suspended
    // in a background tab. Start the authorized download before waiting for paint.
    if (file && file !== "paywall") {
      await downloadAttachmentUrl(
        file.url,
        file.filename,
        "native",
        undefined,
        signal,
      );
    }
    await set(hideAppSkeleton$, signal);
  },
);
