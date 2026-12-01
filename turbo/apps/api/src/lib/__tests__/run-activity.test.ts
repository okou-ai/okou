import { describe, expect, it } from "vitest";

import { activityExcerpt, activityPhrases } from "../run-activity";

const NUL = String.fromCharCode(0);
const LONE_HIGH_SURROGATE = String.fromCharCode(0xd8_3d);
const LONE_LOW_SURROGATE = String.fromCharCode(0xde_00);
const ASTRAL = String.fromCodePoint(0x1_f6_00);

describe("activityExcerpt", () => {
  it("drops code points that PostgreSQL refuses inside jsonb", () => {
    const excerpt = activityExcerpt(
      `a${NUL}b${LONE_HIGH_SURROGATE}c${LONE_LOW_SURROGATE}d`,
    );

    expect(excerpt).toBe("abcd");
  });

  it("keeps a paired surrogate intact and counts it as one code point", () => {
    const excerpt = activityExcerpt(`${ASTRAL}tail`);

    expect(excerpt).toBe(`${ASTRAL}tail`);
  });

  it("bounds long input by code points rather than UTF-16 units", () => {
    expect(Array.from(activityExcerpt(ASTRAL.repeat(800)))).toHaveLength(700);
  });
});

describe("activityPhrases", () => {
  it("parses up to four plain-text lines and rejects markdown or control characters", () => {
    expect(activityPhrases("Checking files\nRunning tests")).toStrictEqual([
      "Checking files",
      "Running tests",
    ]);
    expect(activityPhrases("**Markdown**")).toBeNull();
    expect(activityPhrases("one\ntwo\nthree\nfour\nfive")).toBeNull();
    expect(activityPhrases(null)).toBeNull();
  });
});
