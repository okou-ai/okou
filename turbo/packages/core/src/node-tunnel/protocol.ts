export const IROH_CONTROL_VERSION = 3;
export const MAX_STREAMS = 128;

const decoder = new TextDecoder();

export function decodeJson(payload: Uint8Array): unknown {
  try {
    return JSON.parse(decoder.decode(payload));
  } catch {
    return null;
  }
}
