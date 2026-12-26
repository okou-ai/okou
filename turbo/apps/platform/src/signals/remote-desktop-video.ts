import { throwIfAbort } from "./utils.ts";

const AVC = 1;
const HEVC = 2;

async function supported(codec: string, flag: number) {
  if (typeof VideoDecoder === "undefined") {
    return 0;
  }
  const result = await VideoDecoder.isConfigSupported({
    codec,
    optimizeForLatency: true,
  });
  return result.supported ? flag : 0;
}

export async function desktopCapabilities() {
  // A browser can reject one codec probe and still support the other.
  const probes = await Promise.allSettled([
    supported("avc1.42e02a", AVC),
    supported("hvc1.1.6.L153.B0", HEVC),
  ]);
  let flags = 0;
  for (const probe of probes) {
    if (probe.status === "rejected") {
      throwIfAbort(probe.reason);
    } else {
      flags |= probe.value;
    }
  }
  if (!flags) {
    throw new Error("Desktop requires an H.264 or HEVC decoder");
  }
  return flags;
}
