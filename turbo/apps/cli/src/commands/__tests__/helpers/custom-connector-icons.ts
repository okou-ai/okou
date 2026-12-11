import { randomFillSync } from "node:crypto";
import { PhotonImage } from "@silvia-odwyer/photon-node";

export function iconFixture({
  width = 64,
  height = 32,
  format = "png",
  orientation,
  noise = false,
}: {
  width?: number;
  height?: number;
  format?: "png" | "jpg" | "webp";
  orientation?: number;
  noise?: boolean;
} = {}): Buffer {
  const pixels = new Uint8Array(width * height * 4);
  if (noise) {
    randomFillSync(pixels);
  } else {
    for (let y = 0; y < height; y++) {
      for (let x = 0; x < width; x++) {
        pixels.set(
          x < width / 2 ? [255, 0, 0, 255] : [0, 0, 255, 255],
          (y * width + x) * 4,
        );
      }
    }
  }
  const image = new PhotonImage(pixels, width, height);
  try {
    if (format === "jpg") {
      const jpeg = Buffer.from(image.get_bytes_jpeg(95));
      if (orientation === undefined) {
        return jpeg;
      }
      // An EXIF APP1 segment with one TIFF orientation entry.
      const exif = Buffer.from([
        0xff,
        0xe1,
        0,
        34,
        0x45,
        0x78,
        0x69,
        0x66,
        0,
        0,
        0x49,
        0x49,
        42,
        0,
        8,
        0,
        0,
        0,
        1,
        0,
        0x12,
        1,
        3,
        0,
        1,
        0,
        0,
        0,
        orientation,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
      ]);
      return Buffer.concat([jpeg.subarray(0, 2), exif, jpeg.subarray(2)]);
    }
    return Buffer.from(
      format === "webp" ? image.get_bytes_webp() : image.get_bytes(),
    );
  } finally {
    image.free();
  }
}

export function decodeIcon(dataUrl: string) {
  const image = PhotonImage.new_from_byteslice(
    Buffer.from(dataUrl.split(",")[1] ?? "", "base64"),
  );
  try {
    return {
      width: image.get_width(),
      height: image.get_height(),
      pixels: image.get_raw_pixels(),
    };
  } finally {
    image.free();
  }
}
