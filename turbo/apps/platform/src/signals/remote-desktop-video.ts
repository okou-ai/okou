const AVC = 1;
const HEVC = 2;
async function supported(codec: string) {
  if (typeof VideoDecoder === "undefined") {
    return false;
  }
  const [result] = await Promise.allSettled([
    VideoDecoder.isConfigSupported({ codec, optimizeForLatency: true }),
  ]);
  return result.status === "fulfilled" && result.value.supported;
}

export async function desktopCapabilities() {
  const [avc, hevc] = await Promise.all([
    supported("avc1.42e02a"),
    supported("hvc1.1.6.L153.B0"),
  ]);
  if (!avc && !hevc) {
    throw new Error("Desktop requires an H.264 or HEVC decoder");
  }
  return (avc ? AVC : 0) | (hevc ? HEVC : 0);
}
