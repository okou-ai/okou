import { command } from "ccstate";
import { createObjectUrlResource } from "../object-url-resource.ts";
import { onRef } from "../utils.ts";

export const thumbnailRef$ = onRef(
  command(
    (_context, element: HTMLImageElement, blob: Blob, signal: AbortSignal) => {
      element.src = createObjectUrlResource(blob, signal).url;
    },
  ),
);
