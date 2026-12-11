import {
  CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES,
  CUSTOM_CONNECTOR_ICON_MAX_DIMENSION,
  CUSTOM_CONNECTOR_ICON_MIN_DIMENSION,
  CUSTOM_CONNECTOR_ICON_SIZE,
  customConnectorIconDataUrlSchema,
} from "@okouai/api-contracts/validators/custom-connector-icon";
import { createDeferredPromise } from "../signals/utils.ts";

export type ConnectorIconError = "type" | "size" | "dimensions" | "unreadable";
type IconResult = { dataUrl: string } | { error: ConnectorIconError };

function renderIcon(image: HTMLImageElement): IconResult {
  if (
    image.naturalWidth < CUSTOM_CONNECTOR_ICON_MIN_DIMENSION ||
    image.naturalHeight < CUSTOM_CONNECTOR_ICON_MIN_DIMENSION ||
    image.naturalWidth > CUSTOM_CONNECTOR_ICON_MAX_DIMENSION ||
    image.naturalHeight > CUSTOM_CONNECTOR_ICON_MAX_DIMENSION
  ) {
    return { error: "dimensions" };
  }
  const canvas = document.createElement("canvas");
  canvas.width = CUSTOM_CONNECTOR_ICON_SIZE;
  canvas.height = CUSTOM_CONNECTOR_ICON_SIZE;
  const context = canvas.getContext("2d");
  if (!context) {
    return { error: "unreadable" };
  }
  const scale =
    CUSTOM_CONNECTOR_ICON_SIZE /
    Math.max(image.naturalWidth, image.naturalHeight);
  const width = image.naturalWidth * scale;
  const height = image.naturalHeight * scale;
  context.drawImage(
    image,
    (canvas.width - width) / 2,
    (canvas.height - height) / 2,
    width,
    height,
  );
  const result = customConnectorIconDataUrlSchema.safeParse(
    canvas.toDataURL("image/png"),
  );
  return result.success ? { dataUrl: result.data } : { error: "size" };
}

export async function normalizeConnectorIcon(
  file: File,
  signal: AbortSignal,
): Promise<IconResult> {
  signal.throwIfAborted();
  if (!["image/png", "image/jpeg", "image/webp"].includes(file.type)) {
    return { error: "type" };
  }
  if (file.size > CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES) {
    return { error: "size" };
  }
  const decoded = createDeferredPromise<boolean>(signal);
  const image = new Image();
  const url = URL.createObjectURL(file);
  const onLoad = () => {
    decoded.resolve(true);
  };
  const onError = () => {
    decoded.resolve(false);
  };
  image.addEventListener("load", onLoad, { once: true, signal });
  image.addEventListener("error", onError, { once: true, signal });
  image.src = url;
  const render = async (): Promise<IconResult> => {
    const readable = await decoded.promise;
    signal.throwIfAborted();
    return readable ? renderIcon(image) : { error: "unreadable" };
  };
  return await render().finally(() => {
    image.removeEventListener("load", onLoad);
    image.removeEventListener("error", onError);
    image.removeAttribute("src");
    URL.revokeObjectURL(url);
  });
}
