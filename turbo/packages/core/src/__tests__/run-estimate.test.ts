import { describe, expect, it } from "vitest";
import {
  calibrateRunEstimate,
  INITIAL_RUN_ESTIMATE_RATES,
  predictRunEstimate,
  runEstimateMinuteRange,
} from "../run-estimate";

const website = INITIAL_RUN_ESTIMATE_RATES.website;
const sample = {
  kind: "website" as const,
  pages: null,
  images: 0,
  actualSeconds: 540,
  actualCredits: 140,
};

function repeat<T>(value: T, count = 30) {
  return Array.from({ length: count }, () => {
    return value;
  });
}

describe("run estimate calibration", () => {
  it("requires 30 training runs and an independent holdout", () => {
    expect(
      calibrateRunEstimate(website, repeat(sample, 29), [sample]),
    ).toBeNull();
    expect(calibrateRunEstimate(website, repeat(sample), [])).toBeNull();
  });

  it("fits medians on the training set alone and compares against the live rates", () => {
    const training = [
      ...repeat(sample, 29),
      { ...sample, actualSeconds: 7200, actualCredits: 9000 },
    ];
    const validation = repeat(
      { ...sample, actualSeconds: 580, actualCredits: 150 },
      40,
    );
    const rates = { secondsPerUnit: 540, creditsPerUnit: 140 };
    expect(calibrateRunEstimate(website, training, validation)).toEqual(rates);
    expect(calibrateRunEstimate(rates, training, validation)).toBeNull();
  });

  it("keeps the live time when fewer runs hit the displayed band despite lower absolute error", () => {
    // 7 minutes is on the old 7–9 minute boundary. It misses 8–10 minutes.
    const validation = [420, 540, 990].map((actualSeconds) => {
      return { ...sample, actualSeconds };
    });
    expect(calibrateRunEstimate(website, repeat(sample), validation)).toEqual({
      secondsPerUnit: 480,
      creditsPerUnit: 140,
    });
  });

  it("can improve time alone and rejects ties for each metric", () => {
    expect(
      calibrateRunEstimate(website, repeat(sample), [
        { ...sample, actualCredits: 120 },
      ]),
    ).toEqual({
      secondsPerUnit: 540,
      creditsPerUnit: 120,
    });
    expect(
      calibrateRunEstimate(website, repeat(sample), [
        { ...sample, actualSeconds: 510, actualCredits: 130 },
      ]),
    ).toBeNull();
  });

  it("fits per slide after subtracting the one-minute batch and per-image credit cost", () => {
    const deck = {
      kind: "presentation" as const,
      pages: 10,
      images: 3,
      actualSeconds: 560,
      actualCredits: 410,
    };
    const rates = calibrateRunEstimate(
      INITIAL_RUN_ESTIMATE_RATES.presentation,
      repeat(deck),
      [{ ...deck, pages: 6, images: 0, actualSeconds: 300, actualCredits: 74 }],
    );
    expect(rates).toEqual({ secondsPerUnit: 50, creditsPerUnit: 9 });
    if (rates) {
      expect(
        predictRunEstimate({ ...deck, pages: 6, images: 4 }, rates),
      ).toEqual({
        estimatedSeconds: 360,
        estimatedCredits: 474,
      });
    }
  });

  it("fits standalone images per item while keeping the fixed fee and half-minute labels", () => {
    const image = {
      kind: "image" as const,
      pages: null,
      images: 2,
      actualSeconds: 414,
      actualCredits: 175,
    };
    expect(
      calibrateRunEstimate(INITIAL_RUN_ESTIMATE_RATES.image, repeat(image), [
        { ...image, images: 1, actualSeconds: 210, actualCredits: 95 },
      ]),
    ).toEqual({ secondsPerUnit: 210, creditsPerUnit: 80 });
    expect(
      runEstimateMinuteRange({ kind: "image", estimatedSeconds: 210 }),
    ).toEqual({ low: 2.5, high: 4.5 });
  });

  it("scores against the rounded chat interval, including the short-task upper bound", () => {
    expect(
      runEstimateMinuteRange({ kind: "presentation", estimatedSeconds: 40 }),
    ).toEqual({ low: 0, high: 2 });
    expect(
      runEstimateMinuteRange({ kind: "presentation", estimatedSeconds: 320 }),
    ).toEqual({ low: 5, high: 7 });
  });
});
