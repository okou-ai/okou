import { command, state } from "ccstate";
import { triggerBlobDownload } from "../views/okou-page/attachment-url.ts";

// A pinned preview may keep fetching while the page beneath it changes.
// Bind delivery and cleanup to the page active at handoff, not at click time.
function createAttachmentPage(page: AbortSignal) {
  return {
    save(blob: Blob, filename: string) {
      triggerBlobDownload(blob, filename, page);
    },
    releaseAfterView(release: () => void, view: AbortSignal) {
      const leave = () => {
        if (view.aborted) {
          release();
        } else {
          view.addEventListener("abort", release, { once: true });
        }
      };
      if (page.aborted) {
        leave();
      } else {
        page.addEventListener("abort", leave, { once: true });
      }
    },
  };
}

const attachmentPage$ = state<ReturnType<typeof createAttachmentPage> | null>(
  null,
);

export const setupAttachmentPage$ = command(({ set }, page: AbortSignal) => {
  set(attachmentPage$, createAttachmentPage(page));
});

export const saveAttachmentBlob$ = command(
  ({ get }, blob: Blob, filename: string) => {
    const page = get(attachmentPage$);
    if (!page) {
      throw new Error("Attachment downloads require a page");
    }
    page.save(blob, filename);
  },
);

// A reopened attachment can reuse its result while either owner is alive.
export const onAttachmentReleased$ = command(
  ({ get }, release: () => void, view: AbortSignal) => {
    const page = get(attachmentPage$);
    if (!page) {
      throw new Error("Attachment cleanup requires a page");
    }
    page.releaseAfterView(release, view);
  },
);
