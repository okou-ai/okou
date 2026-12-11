import { string } from "zod";

export const CUSTOM_CONNECTOR_ICON_SIZE = 256;
export const CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES = 2 * 1024 * 1024;
export const CUSTOM_CONNECTOR_ICON_MIN_DIMENSION = 32;
export const CUSTOM_CONNECTOR_ICON_MAX_DIMENSION = 4096;
const CUSTOM_CONNECTOR_ICON_MAX_BYTES = 128 * 1024;
const PNG_PREFIX = "data:image/png;base64,";
const PNG_DATA_URL =
  /^data:image\/png;base64,(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/u;

/** Only bounded, square PNGs are accepted; URLs and active image formats are not. */
export const customConnectorIconDataUrlSchema = string()
  .max(PNG_PREFIX.length + 4 * Math.ceil(CUSTOM_CONNECTOR_ICON_MAX_BYTES / 3))
  .regex(PNG_DATA_URL)
  .refine((value) => {
    if (
      value.length >
        PNG_PREFIX.length +
          4 * Math.ceil(CUSTOM_CONNECTOR_ICON_MAX_BYTES / 3) ||
      !PNG_DATA_URL.test(value)
    ) {
      return false;
    }
    const bytes = Uint8Array.from(
      atob(value.slice(PNG_PREFIX.length)),
      (char) => {
        return char.charCodeAt(0);
      },
    );
    if (bytes.length < 45 || bytes.length > CUSTOM_CONNECTOR_ICON_MAX_BYTES) {
      return false;
    }
    const header = new DataView(bytes.buffer);
    return (
      header.getUint32(0) === 0x89504e47 &&
      header.getUint32(4) === 0x0d0a1a0a &&
      header.getUint32(8) === 13 &&
      header.getUint32(12) === 0x49484452 &&
      header.getUint32(16) === CUSTOM_CONNECTOR_ICON_SIZE &&
      header.getUint32(20) === CUSTOM_CONNECTOR_ICON_SIZE &&
      header.getUint32(bytes.length - 12) === 0 &&
      header.getUint32(bytes.length - 8) === 0x49454e44 &&
      header.getUint32(bytes.length - 4) === 0xae426082
    );
  }, "Choose a 256 × 256 PNG icon up to 128 KiB");
