// Version of the Okou service messages, independent of the transport and ALPN.
export const PROTOCOL_VERSION = 2;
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
