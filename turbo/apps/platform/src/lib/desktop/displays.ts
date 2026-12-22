export interface RemoteDisplay {
  readonly id: number;
  readonly width: number;
  readonly height: number;
  readonly primary: boolean;
}

export interface DesktopDisplays {
  readonly epoch: number;
  readonly selection: number;
  readonly active: number;
  readonly width: number;
  readonly height: number;
  readonly displays: readonly RemoteDisplay[];
}

// OKS2 integers are big endian. The first 16 bytes describe the capture.
// Each remaining record is a session-local ID, logical bounds and primary flag.
export function readDisplays(bytes: Uint8Array): DesktopDisplays {
  const packet = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const epoch = packet.getUint32(0);
  const selection = packet.getUint32(4);
  const active = packet.getUint32(8);
  const width = packet.getUint16(12);
  const height = packet.getUint16(14);
  const displays: RemoteDisplay[] = [];
  const ids = new Set<number>();
  for (let offset = 16; offset < bytes.length; offset += 9) {
    const id = packet.getUint32(offset);
    const w = packet.getUint16(offset + 4);
    const h = packet.getUint16(offset + 6);
    const primary = packet.getUint8(offset + 8);
    if (!id || ids.has(id) || !w || !h || primary > 1) {
      throw new Error("Invalid desktop monitor");
    }
    ids.add(id);
    displays.push({ id, width: w, height: h, primary: primary === 1 });
  }
  if (
    !epoch ||
    (active
      ? !ids.has(active) || !width || width > 3840 || !height || height > 2160
      : width !== 0 || height !== 0)
  ) {
    throw new Error("Invalid desktop geometry");
  }
  return { epoch, selection, active, width, height, displays };
}

export function displayCommand(kind: 4 | 6 | 7, value: number) {
  const bytes = new Uint8Array(5);
  bytes[0] = kind;
  new DataView(bytes.buffer).setUint32(1, value);
  return bytes;
}
