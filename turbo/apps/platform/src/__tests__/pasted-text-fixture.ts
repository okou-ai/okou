import { vi } from "vitest";

// Exercise the browser-reported byte limit with a small UTF-8 sample.
export function reportPastedFileSize(bytes: number) {
  const original = Object.getOwnPropertyDescriptor(Blob.prototype, "size")?.get;
  if (!original) {
    throw new Error("Blob size getter missing");
  }
  vi.spyOn(Blob.prototype, "size", "get").mockImplementation(function (
    this: Blob,
  ) {
    return this instanceof File && this.name === "Pasted text-1.txt"
      ? bytes
      : Number(original.call(this));
  });
}
