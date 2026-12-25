import { readFile } from "node:fs/promises";
import { relative } from "node:path";
import { BaseSequencer, type TestSpecification } from "vitest/node";

const APP_PROJECT_NAME = "@okouai/app";
const PAGE_FIXED_OVERHEAD_MS = 5400;
const PAGE_PER_TEST_MS = 600;
const PAGE_PER_BYTE_MS = 0.15;
const UNIT_FIXED_OVERHEAD_MS = 2000;
const UNIT_PER_TEST_MS = 150;
const UNIT_PER_BYTE_MS = 0.05;
const DEFAULT_EXTERNAL_EACH_CASES = 4;

const PLAIN_TEST_RE =
  /\b(?:test|it)\s*(?:\.(?:only|skip|concurrent|sequential|fails))*\s*\(/gu;
const EACH_INLINE_RE = /\b(?:test|it)\.(?:each|for)\s*(?:<[^>]*>)?\s*\(\s*\[/gu;
const EACH_IDENT_RE =
  /\b(?:test|it)\.(?:each|for)\s*(?:<[^>]*>)?\s*\(\s*([A-Za-z_$][\w$]*)\b/gu;
const ARRAY_DECL_RE =
  /\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)(?:\s*:[^=]+)?\s*=\s*\[/gu;
const PAGE_TEST_MARKER_RE = /\b(?:setupPage|startPage|page-helper|render)\b/u;

function countArrayLiteralElements(
  content: string,
  openBracketIndex: number,
): number {
  let depth = 0;
  let elements = 0;
  let inString: string | null = null;
  let inLineComment = false;
  let inBlockComment = false;
  let escaped = false;
  let hasToken = false;

  for (let i = openBracketIndex; i < content.length; i++) {
    const ch = content[i];
    const next = content[i + 1];

    if (inLineComment) {
      if (ch === "\n") inLineComment = false;
      continue;
    }
    if (inBlockComment) {
      if (ch === "*" && next === "/") {
        inBlockComment = false;
        i++;
      }
      continue;
    }
    if (inString !== null) {
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === inString) {
        inString = null;
      }
      continue;
    }

    if (ch === "/" && next === "/") {
      inLineComment = true;
      i++;
      continue;
    }
    if (ch === "/" && next === "*") {
      inBlockComment = true;
      i++;
      continue;
    }
    if (ch === '"' || ch === "'" || ch === "`") {
      inString = ch;
      if (depth === 1) hasToken = true;
      continue;
    }
    if (ch === "[" || ch === "(" || ch === "{") {
      if (depth === 1) hasToken = true;
      depth++;
      continue;
    }
    if (ch === "]" || ch === ")" || ch === "}") {
      depth--;
      if (depth === 0) {
        if (hasToken) elements++;
        return Math.max(elements, 1);
      }
      continue;
    }
    if (ch === "," && depth === 1) {
      if (hasToken) elements++;
      hasToken = false;
      continue;
    }
    if (depth === 1 && !/\s/u.test(ch)) {
      hasToken = true;
    }
  }

  return Math.max(elements, 1);
}

function indexNamedArrayElements(content: string): Map<string, number> {
  const counts = new Map<string, number>();
  for (const match of content.matchAll(ARRAY_DECL_RE)) {
    const ident = match[1];
    if (!ident || counts.has(ident)) continue;
    const openBracketIndex = match.index + match[0].length - 1;
    counts.set(ident, countArrayLiteralElements(content, openBracketIndex));
  }
  return counts;
}

function estimateAppTestWeightFromSource(content: string): number {
  const plainCount = content.match(PLAIN_TEST_RE)?.length ?? 0;

  let eachCount = 0;
  for (const match of content.matchAll(EACH_INLINE_RE)) {
    const openBracketIndex = match.index + match[0].length - 1;
    eachCount += countArrayLiteralElements(content, openBracketIndex);
  }
  let namedArrays: Map<string, number> | null = null;
  for (const match of content.matchAll(EACH_IDENT_RE)) {
    const ident = match[1];
    namedArrays ??= indexNamedArrayElements(content);
    const resolved = ident ? (namedArrays.get(ident) ?? null) : null;
    eachCount += resolved ?? DEFAULT_EXTERNAL_EACH_CASES;
  }

  const estimatedTests = Math.max(plainCount + eachCount, 1);
  const byteSize = Buffer.byteLength(content, "utf8");
  const isPageTest = PAGE_TEST_MARKER_RE.test(content);

  if (isPageTest) {
    return (
      PAGE_FIXED_OVERHEAD_MS +
      PAGE_PER_TEST_MS * estimatedTests +
      PAGE_PER_BYTE_MS * byteSize
    );
  }
  return (
    UNIT_FIXED_OVERHEAD_MS +
    UNIT_PER_TEST_MS * estimatedTests +
    UNIT_PER_BYTE_MS * byteSize
  );
}

async function estimateFileWeight(moduleId: string): Promise<number> {
  const content = await readFile(moduleId, "utf8");
  return estimateAppTestWeightFromSource(content);
}

function compareStrings(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

function shuffleWithSeed<T>(items: readonly T[], seed: number): T[] {
  const result = [...items];
  let state = seed >>> 0;
  for (let i = result.length - 1; i > 0; i--) {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    const j = state % (i + 1);
    const tmp = result[i]!;
    result[i] = result[j]!;
    result[j] = tmp;
  }
  return result;
}

function isAppOnlyRun(files: readonly TestSpecification[]): boolean {
  return (
    files.length > 0 &&
    files.every((spec) => spec.project.name === APP_PROJECT_NAME)
  );
}

/**
 * Balances `@okouai/app` shards with deterministic LPT bin-packing based on
 * static file weight (fixed happy-dom/import overhead, test + test.each case
 * count, and file size) instead of Vitest's weight-blind SHA-1 equal-count
 * slicing. Non-app projects fall back to Vitest's BaseSequencer.
 */
export class WeightedShardSequencer extends BaseSequencer {
  async shard(files: TestSpecification[]): Promise<TestSpecification[]> {
    const shard = this.ctx.config.shard;
    if (!shard || !isAppOnlyRun(files)) {
      return super.shard(files);
    }

    const { index, count } = shard;
    const root = this.ctx.config.root;
    const weighted = await Promise.all(
      files.map(async (spec) => ({
        spec,
        relPath: relative(root, spec.moduleId).replaceAll("\\", "/"),
        weight: await estimateFileWeight(spec.moduleId),
      })),
    );

    weighted.sort((a, b) => {
      if (b.weight !== a.weight) return b.weight - a.weight;
      return compareStrings(a.relPath, b.relPath);
    });

    const buckets: TestSpecification[][] = Array.from(
      { length: count },
      () => [],
    );
    const loads = new Float64Array(count);

    for (const entry of weighted) {
      let lightest = 0;
      for (let i = 1; i < count; i++) {
        if (loads[i]! < loads[lightest]!) {
          lightest = i;
        }
      }
      buckets[lightest]!.push(entry.spec);
      loads[lightest] = loads[lightest]! + entry.weight;
    }

    const bucket = buckets[index - 1];
    if (!bucket) {
      throw new Error(
        `Invalid Vitest shard index ${index} for shard count ${count}`,
      );
    }
    return bucket;
  }

  async sort(files: TestSpecification[]): Promise<TestSpecification[]> {
    const { sequence } = this.ctx.config;
    if (sequence.shuffle) {
      const canonical = [...files].sort(
        (a, b) =>
          compareStrings(a.project.name, b.project.name) ||
          compareStrings(a.moduleId, b.moduleId) ||
          compareStrings(a.pool, b.pool),
      );
      return shuffleWithSeed(canonical, sequence.seed);
    }

    if (!isAppOnlyRun(files) || files.length <= 1) {
      return super.sort(files);
    }

    const cache = this.ctx.cache;
    const hasAllCached = files.every(
      (spec) => cache.getTestSpecificationResult(spec) !== undefined,
    );
    if (hasAllCached) {
      return super.sort(files);
    }

    const root = this.ctx.config.root;
    const weighted = await Promise.all(
      files.map(async (spec) => ({
        spec,
        relPath: relative(root, spec.moduleId).replaceAll("\\", "/"),
        weight: await estimateFileWeight(spec.moduleId),
      })),
    );

    weighted.sort((a, b) => {
      if (b.weight !== a.weight) return b.weight - a.weight;
      return compareStrings(a.relPath, b.relPath);
    });

    return weighted.map((entry) => entry.spec);
  }
}
