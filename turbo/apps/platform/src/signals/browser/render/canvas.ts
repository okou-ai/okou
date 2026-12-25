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

export interface DecodedFrame {
  source: CanvasImageSource;
  width: number;
  height: number;
  close: () => void;
}

interface QueuedFrame {
  data: string;
  generation: number;
  painted: (raster: Viewport) => void;
  failed: (error: CdpFault) => void;
  accept: ((raster: Viewport) => boolean) | undefined;
}

async function decodeImage(data: string): Promise<DecodedFrame> {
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
  const image = await createImageBitmap(new Blob([bytes]));
  return {
    source: image,
    width: image.width,
    height: image.height,
    close: () => {
      return image.close();
    },
  };
}

function frameRaster(image: DecodedFrame): Viewport | CdpFault {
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
    if (!decoding) {
      detach(drain(), Reason.DomCallback, "browser frame rendering");
    }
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

  /** Only decode and validate native bytes here. The caller owns painting. */
  async function render(frame: QueuedFrame) {
    const image = await decodeImage(frame.data);
    const raster = frameRaster(image);
    if (raster instanceof CdpFault) {
      image.close();
      throw raster;
    }
    return { image, raster };
  }

  function paint(frame: QueuedFrame, image: DecodedFrame, raster: Viewport) {
    using _image = {
      [Symbol.dispose]: () => {
        return image.close();
      },
    };
    if (disposed || frame.generation !== generation) {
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
    context.drawImage(image.source, 0, 0);
    frame.painted(raster);
  }

  async function drain(): Promise<void> {
    decoding = true;
    // Native decode ownership must end even if a resource or callback throws.
    using _decoding = {
      [Symbol.dispose]: () => {
        decoding = false;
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
        if (!disposed && frame.generation === generation) {
          frame.failed(
            decoded.reason instanceof CdpFault
              ? decoded.reason
              : new CdpFault(
                  "frame",
                  "The browser frame could not be decoded.",
                ),
          );
        }
        continue;
      }
      paint(frame, decoded.value.image, decoded.value.raster);
    }
  }

  return { push, invalidate, reset, dispose };
}
