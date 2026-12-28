import { detach, Reason, throwIfAbort } from "../../utils.ts";

import { CdpFault } from "../cdp/errors.ts";
import type { BrowserByteArrayConstructor } from "../native-types.ts";
import {
  maximumEncodedFrameLength,
  maximumFrameArea,
  maximumFrameDimension,
} from "../display/limits.ts";
import type { Viewport } from "../display/geometry.ts";

export interface FrameSink {
  push(
    data: string,
    painted: (raster: Viewport) => void,
    failed: (error: CdpFault) => void,
    accept?: (raster: Viewport) => boolean,
  ): void;
  invalidate(): void;
  reset(): void;
  dispose(): void;
}

interface QueuedFrame {
  data: string;
  generation: number;
  painted: (raster: Viewport) => void;
  failed: (error: CdpFault) => void;
  accept: ((raster: Viewport) => boolean) | undefined;
}

// Base64 and ImageBitmap are the only fallible native decoders here.
async function render({ data }: QueuedFrame): Promise<ImageBitmap> {
  const byteArray = Uint8Array as BrowserByteArrayConstructor;
  let bytes: Uint8Array<ArrayBuffer>;
  if (byteArray.fromBase64) {
    bytes = byteArray.fromBase64(data);
  } else {
    // CDP sends standard base64. Keep this path until the supported browser
    // floor supplies fromBase64; modern browsers retain native decoding.
    const binary = atob(data);
    bytes = new Uint8Array(binary.length);
    for (let index = 0; index < binary.length; index++) {
      bytes[index] = binary.charCodeAt(index);
    }
  }
  // Decode actual bytes: late frames may still use the previous capture format.
  return await createImageBitmap(new Blob([bytes]));
}

function frameRaster(image: ImageBitmap): Viewport | CdpFault {
  if (
    image.width < 1 ||
    image.height < 1 ||
    image.width > maximumFrameDimension ||
    image.height > maximumFrameDimension ||
    image.width * image.height > maximumFrameArea
  ) {
    return new CdpFault("frame", "The browser sent invalid frame dimensions.");
  }
  return { width: image.width, height: image.height };
}

/** One active decode and one latest queued frame; no semantic viewer state. */
export function createCanvasRenderer(canvas: HTMLCanvasElement): FrameSink {
  const acquired = canvas.getContext("2d", { alpha: false });
  if (!acquired) {
    throw new CdpFault("frame", "Canvas 2D is unavailable.");
  }
  const context = acquired;
  let generation = 0;
  let queued: QueuedFrame | null = null;
  let decoding = false;
  let disposed = false;

  function startDrainIfNeeded(): void {
    if (!disposed && queued && !decoding) {
      detach(drain(), Reason.DomCallback, "browser frame rendering");
    }
  }

  function push(
    data: string,
    painted: (raster: Viewport) => void,
    failed: (error: CdpFault) => void,
    accept?: (raster: Viewport) => boolean,
  ): void {
    if (disposed) {
      return;
    }
    if (data.length > maximumEncodedFrameLength) {
      failed(new CdpFault("frame", "The browser sent an oversized frame."));
      return;
    }
    queued = { data, generation, painted, failed, accept };
    startDrainIfNeeded();
  }

  function invalidate(): void {
    generation++;
    queued = null;
  }

  function reset(): void {
    if (disposed) {
      return;
    }
    invalidate();
    context.clearRect(0, 0, canvas.width, canvas.height);
  }

  function dispose(): void {
    disposed = true;
    // Pixel lifetime belongs to the mounted presentation. Retiring a decoder
    // must neither erase its last frame nor clear a successor's canvas.
    invalidate();
  }

  function paint(frame: QueuedFrame, image: ImageBitmap) {
    using _image = {
      [Symbol.dispose]: () => {
        return image.close();
      },
    };
    if (disposed || frame.generation !== generation) {
      return;
    }
    const raster = frameRaster(image);
    if (raster instanceof CdpFault) {
      frame.failed(raster);
      return;
    }
    if (frame.accept && !frame.accept(raster)) {
      return;
    }
    // Admission can synchronously invalidate or dispose this sink.
    if (disposed || frame.generation !== generation) {
      return;
    }
    if (canvas.width !== image.width) {
      canvas.width = image.width;
    }
    if (canvas.height !== image.height) {
      canvas.height = image.height;
    }
    context.drawImage(image, 0, 0);
    frame.painted(raster);
  }

  async function drain(): Promise<void> {
    decoding = true;
    // Native decode ownership must end even if a resource or callback throws.
    using _decoding = {
      [Symbol.dispose]: () => {
        decoding = false;
        // A cancelled decode can leave the next tab's only frame waiting.
        startDrainIfNeeded();
      },
    };
    while (queued && !disposed) {
      const frame = queued;
      queued = null;
      // Browser base64 / ImageBitmap decoders have no common refusal type.
      // Keep subscriber errors outside the decoder's translation boundary.
      const [decoded] = await Promise.allSettled([render(frame)]);
      if (decoded.status === "rejected") {
        throwIfAbort(decoded.reason);
        const error: unknown = decoded.reason;
        // Some decoders reject malformed images with a plain Error. Only the
        // native decoding operation is covered, never paint, close or observers.
        if (
          !(error instanceof Error || error instanceof DOMException) ||
          ![
            "InvalidCharacterError",
            "InvalidStateError",
            "EncodingError",
            "SyntaxError",
            "Error",
          ].includes(error.name)
        ) {
          throw error;
        }
        if (!disposed && frame.generation === generation) {
          frame.failed(
            new CdpFault("frame", "The browser frame could not be decoded."),
          );
        }
        continue;
      }
      paint(frame, decoded.value);
    }
  }

  return { push, invalidate, reset, dispose };
}
