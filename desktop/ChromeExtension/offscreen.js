import { bytesToBase64, decode } from "./common.js";
async function crop(data, rect) {
  const bitmap = await createImageBitmap(
    new Blob([decode(data)], { type: "image/png" }),
  );
  try {
    const scaleX = bitmap.width / rect.viewportWidth;
    const scaleY = bitmap.height / rect.viewportHeight;
    const w = Math.ceil(rect.width * scaleX);
    const h = Math.ceil(rect.height * scaleY);
    const canvas = new OffscreenCanvas(w, h);
    canvas
      .getContext("2d")
      .drawImage(bitmap, rect.x * scaleX, rect.y * scaleY, w, h, 0, 0, w, h);
    const png = await canvas.convertToBlob({ type: "image/png" });
    return bytesToBase64(new Uint8Array(await png.arrayBuffer()));
  } finally {
    bitmap.close();
  }
}
chrome.runtime.onMessage.addListener((request, sender, reply) => {
  if (sender.id !== chrome.runtime.id || sender.tab || request.kind !== "crop")
    return;
  crop(request.data, request.rect).then(reply, () => reply(null));
  return true;
});
