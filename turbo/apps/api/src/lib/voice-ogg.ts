// RFC 7845. The recording has one logical mono stream. Only the final
// granule position needs the duration, so earlier pages never need patching.
import { MAX_TOTAL_AUDIO_BYTES } from "@okouai/api-contracts/contracts/voice-clips";
import type { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import type { infer as zInfer } from "zod";

export type VoicePatch = zInfer<typeof uploadsContract.voice.body>;

export interface OpusPosition {
  offset: number;
  page: number;
  preSkip: number;
}

function page(
  packets: Buffer[],
  flags: number,
  sequence: number,
  granule: number,
) {
  const lengths: number[] = [];
  for (const packet of packets) {
    for (let n = packet.length; n >= 255; n -= 255) {
      lengths.push(255);
    }
    lengths.push(packet.length % 255);
  }
  const header = Buffer.alloc(27 + lengths.length);
  header.write("OggS");
  header[5] = flags;
  header.writeUInt32LE(granule, 6);
  header.writeUInt32LE(1, 14);
  header.writeUInt32LE(sequence, 18);
  header[26] = lengths.length;
  header.set(lengths, 27);
  const bytes = Buffer.concat([header, ...packets]);
  let crc = 0;
  for (const byte of bytes) {
    crc ^= byte << 24;
    for (let bit = 0; bit < 8; bit++) {
      crc = (crc << 1) ^ (crc < 0 ? 0x04_c1_1d_b7 : 0);
    }
  }
  bytes.writeUInt32LE(crc >>> 0, 22);
  return bytes;
}

function headers(preSkip: number) {
  const head = Buffer.alloc(19);
  head.write("OpusHead");
  head[8] = 1;
  head[9] = 1;
  head.writeUInt16LE(preSkip, 10);
  head.writeUInt32LE(16_000, 12);
  const tags = Buffer.alloc(20);
  tags.write("OpusTags");
  tags.writeUInt32LE(4, 8);
  tags.write("Okou", 12);
  return [page([head], 2, 0, 0), page([tags], 0, 1, 0)];
}

// RFC 6716 §3.1. Ogg granules always use 48 kHz, including 16 kHz capture.
function packetSamples(packet: Buffer) {
  const toc = packet[0]!;
  const config = toc >> 3;
  const code = toc & 3;
  const count = code === 0 ? 1 : code === 3 ? (packet[1] ?? 0) & 63 : 2;
  const frame =
    config >= 16
      ? 120 << (config & 3)
      : config >= 12
        ? 480 << (config & 1)
        : (config & 3) === 3
          ? 2880
          : 480 << (config & 3);
  return count * frame;
}

function monoPacket(encoded: string) {
  const packet = Buffer.from(encoded, "base64");
  if (
    !packet.length ||
    packet.length > 1275 ||
    packet.toString("base64") !== encoded
  ) {
    return null;
  }
  if (packet[0]! & 4 || packetSamples(packet) !== 960) {
    return null;
  }
  return packet;
}

function packetRange(patch: VoicePatch, previous?: OpusPosition) {
  const preSkip = patch.preSkip ?? 312;
  if (previous && preSkip !== previous.preSkip) {
    return null;
  }
  // Bound R2 work per recording, even for untrusted clients.
  if (
    !patch.packets.length ||
    (patch.samples === undefined && patch.packets.length !== 250)
  ) {
    return null;
  }
  // A mono 20 ms frame spans exactly 960 Opus granules. Only the
  // final packet can contain encoder padding after the last sample.
  const offset = patch.offset + patch.packets.length;
  const granule = offset * 960;
  if (granule > ((MAX_TOTAL_AUDIO_BYTES - 44) / 2) * 3 + preSkip + 960) {
    return null;
  }
  const end =
    patch.samples === undefined ? undefined : patch.samples * 3 + preSkip;
  if (end !== undefined && (end > granule || end <= granule - 960)) {
    return null;
  }
  return { preSkip, offset, granule, end };
}

export function opusPages(patch: VoicePatch, previous?: OpusPosition) {
  const range = packetRange(patch, previous);
  if (!range) {
    return null;
  }
  const { preSkip, offset, granule, end } = range;
  const pages = previous ? [] : headers(preSkip);
  let sequence = previous?.page ?? 2;
  let position = patch.offset * 960;
  let pending: Buffer[] = [];
  for (const encoded of patch.packets) {
    const packet = monoPacket(encoded);
    if (!packet) {
      return null;
    }
    position += 960;
    pending.push(packet);
    // At most 40 * 6 lacing values fit in the one-byte page segment count.
    const last = position === granule;
    if (pending.length === 40 || last) {
      const eos = last && end !== undefined;
      pages.push(page(pending, eos ? 4 : 0, sequence++, eos ? end : position));
      pending = [];
    }
  }
  return {
    position: { offset, page: sequence, preSkip },
    bytes: Buffer.concat(pages),
  };
}
