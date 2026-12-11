import { open } from "node:fs/promises";
import {
  CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES,
  CUSTOM_CONNECTOR_ICON_MAX_DIMENSION,
  CUSTOM_CONNECTOR_ICON_MIN_DIMENSION,
  CUSTOM_CONNECTOR_ICON_SIZE,
  customConnectorIconDataUrlSchema,
} from "@okouai/api-contracts/validators/custom-connector-icon";
import { imageSize } from "image-size";
import type { PhotonImage } from "@silvia-odwyer/photon-node";

type PhotonModule = typeof import("@silvia-odwyer/photon-node");

async function readIconFile(path: string): Promise<Buffer> {
  const file = await open(path, "r");
  try {
    const info = await file.stat();
    if (!info.isFile()) {
      throw new Error("Choose a local PNG, JPG or WebP image file.");
    }
    if (info.size > CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES) {
      throw new Error("Choose a smaller icon image (up to 2 MiB).");
    }
    const buffer = Buffer.alloc(CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES + 1);
    let length = 0;
    while (length < buffer.length) {
      const { bytesRead } = await file.read(
        buffer,
        length,
        buffer.length - length,
        null,
      );
      if (bytesRead === 0) {
        break;
      }
      length += bytesRead;
    }
    if (length > CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES) {
      throw new Error("Choose a smaller icon image (up to 2 MiB).");
    }
    return buffer.subarray(0, length);
  } finally {
    await file.close();
  }
}

function orientedPosition(
  x: number,
  y: number,
  width: number,
  height: number,
  orientation: number,
): readonly [number, number] {
  switch (orientation) {
    case 2:
      return [width - 1 - x, y];
    case 3:
      return [width - 1 - x, height - 1 - y];
    case 4:
      return [x, height - 1 - y];
    case 5:
      return [y, x];
    case 6:
      return [height - 1 - y, x];
    case 7:
      return [height - 1 - y, width - 1 - x];
    case 8:
      return [y, width - 1 - x];
    default:
      return [x, y];
  }
}

function renderIcon(
  image: PhotonImage,
  orientation: number,
  photon: PhotonModule,
): string {
  const size = CUSTOM_CONNECTOR_ICON_SIZE;
  const scale = size / Math.max(image.get_width(), image.get_height());
  const width = Math.max(1, Math.round(image.get_width() * scale));
  const height = Math.max(1, Math.round(image.get_height() * scale));
  const resized = photon.resize(
    image,
    width,
    height,
    photon.SamplingFilter.Lanczos3,
  );
  try {
    const raw = resized.get_raw_pixels();
    const pixels = new Uint8Array(size * size * 4);
    const rotated = orientation >= 5 && orientation <= 8;
    const left = Math.floor((size - (rotated ? height : width)) / 2);
    const top = Math.floor((size - (rotated ? width : height)) / 2);
    for (let y = 0; y < height; y++) {
      for (let x = 0; x < width; x++) {
        const [targetX, targetY] = orientedPosition(
          x,
          y,
          width,
          height,
          orientation,
        );
        const source = (y * width + x) * 4;
        const target = ((targetY + top) * size + targetX + left) * 4;
        pixels.set(raw.subarray(source, source + 4), target);
      }
    }
    const square = new photon.PhotonImage(pixels, size, size);
    try {
      return `data:image/png;base64,${Buffer.from(square.get_bytes()).toString("base64")}`;
    } finally {
      square.free();
    }
  } finally {
    resized.free();
  }
}

export async function readCustomConnectorIcon(path: string): Promise<string> {
  const bytes = await readIconFile(path);
  let metadata;
  try {
    metadata = imageSize(bytes);
  } catch {
    throw new Error(
      "This icon image could not be read. Choose PNG, JPG or WebP.",
    );
  }
  if (!metadata.type || !["png", "jpg", "webp"].includes(metadata.type)) {
    throw new Error("Choose a PNG, JPG or WebP icon image.");
  }
  if (
    metadata.width < CUSTOM_CONNECTOR_ICON_MIN_DIMENSION ||
    metadata.height < CUSTOM_CONNECTOR_ICON_MIN_DIMENSION ||
    metadata.width > CUSTOM_CONNECTOR_ICON_MAX_DIMENSION ||
    metadata.height > CUSTOM_CONNECTOR_ICON_MAX_DIMENSION
  ) {
    throw new Error("Choose an icon between 32 and 4096 px on each side.");
  }
  // The bundled CommonJS chunk exposes Photon's API through its default export.
  const { default: photon } = await import("@silvia-odwyer/photon-node");
  let image: PhotonImage;
  try {
    image = photon.PhotonImage.new_from_byteslice(bytes);
  } catch {
    throw new Error(
      "This icon image could not be decoded. Choose another file.",
    );
  }
  try {
    const result = customConnectorIconDataUrlSchema.safeParse(
      renderIcon(image, metadata.orientation ?? 1, photon),
    );
    if (!result.success) {
      throw new Error("Choose a simpler icon image (saved PNG up to 128 KiB).");
    }
    return result.data;
  } finally {
    image.free();
  }
}
