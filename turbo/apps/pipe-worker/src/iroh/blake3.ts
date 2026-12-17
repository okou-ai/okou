// Minimal zero-dependency BLAKE3 derive_key implementation for iroh-relay 1.7.0
// handshake challenge signing (both v1/v2 and URL-bound v3).

const IV = new Uint32Array([
  0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c,
  0x1f83d9ab, 0x5be0cd19,
]);

const MSG_PERMUTATION = [
  2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8,
] as const;

const CHUNK_LEN = 1024;
const BLOCK_LEN = 64;

const CHUNK_START = 1 << 0;
const CHUNK_END = 1 << 1;
const PARENT = 1 << 2;
const ROOT = 1 << 3;
const DERIVE_KEY_CONTEXT = 1 << 5;
const DERIVE_KEY_MATERIAL = 1 << 6;

const UTF8_ENCODER = new TextEncoder();

function rotr32(value: number, shift: number): number {
  return (value >>> shift) | (value << (32 - shift));
}

function g(
  state: Uint32Array,
  a: number,
  b: number,
  c: number,
  d: number,
  mx: number,
  my: number,
): void {
  state[a] = (state[a]! + state[b]! + mx) >>> 0;
  state[d] = rotr32(state[d]! ^ state[a]!, 16) >>> 0;
  state[c] = (state[c]! + state[d]!) >>> 0;
  state[b] = rotr32(state[b]! ^ state[c]!, 12) >>> 0;
  state[a] = (state[a]! + state[b]! + my) >>> 0;
  state[d] = rotr32(state[d]! ^ state[a]!, 8) >>> 0;
  state[c] = (state[c]! + state[d]!) >>> 0;
  state[b] = rotr32(state[b]! ^ state[c]!, 7) >>> 0;
}

function round(state: Uint32Array, m: Uint32Array): void {
  g(state, 0, 4, 8, 12, m[0]!, m[1]!);
  g(state, 1, 5, 9, 13, m[2]!, m[3]!);
  g(state, 2, 6, 10, 14, m[4]!, m[5]!);
  g(state, 3, 7, 11, 15, m[6]!, m[7]!);

  g(state, 0, 5, 10, 15, m[8]!, m[9]!);
  g(state, 1, 6, 11, 12, m[10]!, m[11]!);
  g(state, 2, 7, 8, 13, m[12]!, m[13]!);
  g(state, 3, 4, 9, 14, m[14]!, m[15]!);
}

function permute(m: Uint32Array): Uint32Array {
  const next = new Uint32Array(16);
  for (let i = 0; i < 16; i += 1) {
    next[i] = m[MSG_PERMUTATION[i]!]!;
  }
  return next;
}

function compress(
  cv: Uint32Array,
  blockWords: Uint32Array,
  counterLow: number,
  counterHigh: number,
  blockLen: number,
  flags: number,
): Uint32Array {
  const state = new Uint32Array(16);
  state.set(cv, 0);
  state[8] = IV[0]!;
  state[9] = IV[1]!;
  state[10] = IV[2]!;
  state[11] = IV[3]!;
  state[12] = counterLow >>> 0;
  state[13] = counterHigh >>> 0;
  state[14] = blockLen >>> 0;
  state[15] = flags >>> 0;

  let m = blockWords;
  for (let r = 0; r < 7; r += 1) {
    round(state, m);
    if (r < 6) {
      m = permute(m);
    }
  }

  for (let i = 0; i < 8; i += 1) {
    state[i] = (state[i]! ^ state[i + 8]!) >>> 0;
    state[i + 8] = (state[i + 8]! ^ cv[i]!) >>> 0;
  }
  return state;
}

function blockToWords(
  input: Uint8Array,
  offset: number,
  length: number,
): Uint32Array {
  const padded = new Uint8Array(BLOCK_LEN);
  padded.set(input.subarray(offset, offset + length), 0);
  const view = new DataView(padded.buffer);
  const words = new Uint32Array(16);
  for (let i = 0; i < 16; i += 1) {
    words[i] = view.getUint32(i * 4, true);
  }
  return words;
}

function bytesToWords8(bytes: Uint8Array): Uint32Array {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const words = new Uint32Array(8);
  for (let i = 0; i < 8; i += 1) {
    words[i] = view.getUint32(i * 4, true);
  }
  return words;
}

function words8ToBytes(words: Uint32Array): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(32);
  const view = new DataView(out.buffer);
  for (let i = 0; i < 8; i += 1) {
    view.setUint32(i * 4, words[i]!, true);
  }
  return out;
}

function compressChunk(
  keyWords: Uint32Array,
  flags: number,
  input: Uint8Array,
  chunkOffset: number,
  chunkLen: number,
  chunkIndex: number,
  isRootChunk: boolean,
): Uint32Array {
  const counterLow = chunkIndex >>> 0;
  const counterHigh = Math.floor(chunkIndex / 0x1_0000_0000) >>> 0;
  let cv = keyWords.slice();
  const numBlocks = chunkLen === 0 ? 1 : Math.ceil(chunkLen / BLOCK_LEN);
  for (let b = 0; b < numBlocks; b += 1) {
    const start = chunkOffset + b * BLOCK_LEN;
    const len = Math.min(BLOCK_LEN, chunkOffset + chunkLen - start);
    let blockFlags = flags;
    if (b === 0) {
      blockFlags |= CHUNK_START;
    }
    if (b === numBlocks - 1) {
      blockFlags |= CHUNK_END;
      if (isRootChunk) {
        blockFlags |= ROOT;
      }
    }
    const blockWords = blockToWords(input, start, len);
    const out = compress(
      cv,
      blockWords,
      counterLow,
      counterHigh,
      len,
      blockFlags,
    );
    cv = out.slice(0, 8);
  }
  return cv;
}

function compressParent(
  left: Uint32Array,
  right: Uint32Array,
  keyWords: Uint32Array,
  flags: number,
): Uint32Array {
  const blockWords = new Uint32Array(16);
  blockWords.set(left, 0);
  blockWords.set(right, 8);
  return compress(keyWords, blockWords, 0, 0, BLOCK_LEN, flags | PARENT).slice(
    0,
    8,
  );
}

function hashWithKey(
  keyWords: Uint32Array,
  flags: number,
  input: Uint8Array,
): Uint8Array<ArrayBuffer> {
  if (input.byteLength <= CHUNK_LEN) {
    const rootCv = compressChunk(
      keyWords,
      flags,
      input,
      0,
      input.byteLength,
      0,
      true,
    );
    return words8ToBytes(rootCv);
  }

  const totalChunks = Math.ceil(input.byteLength / CHUNK_LEN);
  const stack: Uint32Array[] = [];

  for (let chunkIndex = 0; chunkIndex < totalChunks; chunkIndex += 1) {
    const offset = chunkIndex * CHUNK_LEN;
    const len = Math.min(CHUNK_LEN, input.byteLength - offset);
    let cv = compressChunk(
      keyWords,
      flags,
      input,
      offset,
      len,
      chunkIndex,
      false,
    );

    if (chunkIndex < totalChunks - 1) {
      let completed = chunkIndex + 1;
      while ((completed & 1) === 0) {
        const left = stack.pop();
        if (!left) {
          throw new Error("BLAKE3 stack underflow");
        }
        cv = compressParent(left, cv, keyWords, flags);
        completed >>>= 1;
      }
      stack.push(cv);
    } else {
      stack.push(cv);
      while (stack.length > 1) {
        const right = stack.pop()!;
        const left = stack.pop()!;
        const isRoot = stack.length === 0;
        const parentCv = compressParent(
          left,
          right,
          keyWords,
          isRoot ? flags | ROOT : flags,
        );
        if (isRoot) {
          return words8ToBytes(parentCv);
        }
        stack.push(parentCv);
      }
    }
  }

  throw new Error("BLAKE3 failed to produce root chaining value");
}

/** Standard 32-byte BLAKE3 hash (used for test verification). */
export function blake3Hash(input: Uint8Array): Uint8Array<ArrayBuffer> {
  return hashWithKey(IV, 0, input);
}

/** Standard 32-byte BLAKE3 derive_key(context, keyMaterial). */
export function blake3DeriveKey(
  context: string,
  keyMaterial: Uint8Array,
): Uint8Array<ArrayBuffer> {
  const contextKeyBytes = hashWithKey(
    IV,
    DERIVE_KEY_CONTEXT,
    UTF8_ENCODER.encode(context),
  );
  const contextKeyWords = bytesToWords8(contextKeyBytes);
  return hashWithKey(contextKeyWords, DERIVE_KEY_MATERIAL, keyMaterial);
}
