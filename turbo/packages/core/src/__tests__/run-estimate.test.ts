import { describe, expect, it } from "vitest";
import {
  calibrateRunEstimate,
  INITIAL_RUN_ESTIMATE_RATES,
  predictRunEstimate,
  runEstimateMinuteRange,
  type RunEstimateSample,
  summarizeRunEstimateComplexity,
  weeklyPresentationTiming,
} from "../run-estimate";

const end = Date.UTC(2026, 11, 14);
const website = INITIAL_RUN_ESTIMATE_RATES.website;
const sample = {
  kind: "website" as const,
  pages: null,
  images: 0,
  actualSeconds: 540,
  actualCredits: 140,
  imageCredits: 0,
};

function runs(
  count: number,
  daysAgo: number,
  values: Omit<RunEstimateSample, "completedAt"> = sample,
) {
  const completedAt = new Date(end - daysAgo * 86_400_000);
  return Array.from({ length: count }, () => {
    return { ...values, completedAt };
  });
}

describe("weekly Auto presentation time", () => {
  const deck = { ...sample, kind: "presentation" as const, pages: 10 };
  const observations = Array.from({ length: 30 }, (_, index) => {
    const pages = index % 2 === 0 ? 5 : 20;
    return runs(1, index === 0 ? 7 : 1, {
      ...deck,
      pages,
      actualSeconds: pages * (index + 1),
    });
  }).flat();

  it("takes P20 and P90 after normalizing each completed deck, including both edges of the week", () => {
    const timing = weeklyPresentationTiming(
      [
        ...observations,
        ...runs(12, 0, deck),
        ...runs(12, 8, deck),
        ...runs(12, 1, sample),
        ...runs(12, 1, { ...deck, pages: null }),
        ...runs(12, 1, { ...deck, actualSeconds: 0 }),
      ],
      end,
    );
    expect(timing).toEqual({ samples: 30, p20: 6, p50: 16, p90: 27 });
    const estimate = predictRunEstimate(
      { ...deck, images: 2 },
      INITIAL_RUN_ESTIMATE_RATES.presentation,
      42,
      timing,
    );
    expect(estimate).toEqual({
      estimatedSecondsLow: 60,
      estimatedSeconds: 160,
      estimatedSecondsHigh: 270,
      estimatedCredits: 174,
    });
    expect(runEstimateMinuteRange(estimate)).toEqual({ low: 1, high: 5 });
  });

  it("uses the initial interval until the week has 30 usable runs", () => {
    const timing = weeklyPresentationTiming(observations.slice(1), end);
    expect(timing).toEqual({ samples: 29, p20: 16, p50: 20, p90: 35 });
    const estimate = predictRunEstimate(
      { ...deck, pages: 8 },
      INITIAL_RUN_ESTIMATE_RATES.presentation,
      0,
      timing,
    );
    expect(runEstimateMinuteRange(estimate)).toEqual({ low: 2, high: 5 });
  });
});

describe("run estimate complexity", () => {
  const launch = {
    ...sample,
    completedAt: new Date(end - 86_400_000),
    paramsVersion: "v1",
    researchComplexity: "high" as const,
    productionComplexity: null,
    estimatedSeconds: 540,
    estimatedCredits: 100,
  };

  it("scores both edges of the displayed band and strictly counts severe overruns", () => {
    const { day, groups } = summarizeRunEstimateComplexity(
      [
        { ...launch, actualSeconds: 480, actualCredits: 80 },
        { ...launch, actualSeconds: 600, actualCredits: 200 },
        { ...launch, actualSeconds: 660, actualCredits: 201 },
        { ...launch, actualSeconds: 661, actualCredits: 100 },
      ],
      end,
    );
    expect(day).toBe("2026-12-13");
    const stats = {
      samples: 4,
      hits: 2,
      overruns: 2,
      overrunsOverMinute: 1,
      creditsOverDouble: 1,
      secondsError: 241,
      absoluteSecondsError: 361,
      creditsError: 181,
      absoluteCreditsError: 221,
    };
    expect(groups).toMatchObject([
      { ...stats, dimension: "research", level: "high" },
      { ...stats, dimension: "production", level: null },
    ]);
  });

  it("scores presentations against the interval saved at launch", () => {
    const ppt = {
      ...launch,
      kind: "presentation" as const,
      estimatedSeconds: 200,
      estimatedSecondsLow: 160,
      estimatedSecondsHigh: 350,
    };
    const { groups } = summarizeRunEstimateComplexity(
      [120, 360, 361, 421].map((actualSeconds) => {
        return { ...ppt, actualSeconds };
      }),
      end,
    );
    expect(groups[0]).toMatchObject({
      hits: 2,
      overruns: 2,
      overrunsOverMinute: 1,
    });
  });

  it("separates versions and skips image-only runs and adjacent days", () => {
    const { groups } = summarizeRunEstimateComplexity(
      [
        launch,
        { ...launch, paramsVersion: "v2" },
        { ...launch, kind: "image" },
        { ...launch, completedAt: new Date(end) },
        { ...launch, completedAt: new Date(end - 86_400_001) },
      ],
      end,
    );
    expect(groups).toMatchObject([
      { paramsVersion: "v1", dimension: "research", samples: 1 },
      { paramsVersion: "v1", dimension: "production", samples: 1 },
      { paramsVersion: "v2", dimension: "research", samples: 1 },
      { paramsVersion: "v2", dimension: "production", samples: 1 },
    ]);
  });
});

describe("run estimate calibration", () => {
  it("prefers six training days and yesterday even when a wider window qualifies", () => {
    const result = calibrateRunEstimate(
      website,
      [
        ...runs(40, 14, { ...sample, actualSeconds: 900 }),
        ...runs(30, 7),
        ...runs(10, 1),
        ...runs(20, 0),
      ],
      end,
    );
    expect(result).toEqual({
      trainingRuns: 30,
      validationRuns: 10,
      secondsPerUnit: 540,
      creditsPerUnit: 140,
    });
  });

  it("repartitions 11 + 3 days when only 29 runs trained the weekly model", () => {
    const result = calibrateRunEstimate(
      website,
      [...runs(2, 14), ...runs(28, 5), ...runs(1, 3), ...runs(10, 1)],
      end,
    );
    expect(result).toMatchObject({ trainingRuns: 30, validationRuns: 11 });
  });

  it("repartitions 21 + 7 days when the last three days have only nine validation runs", () => {
    const result = calibrateRunEstimate(
      website,
      [...runs(30, 28), ...runs(30, 7), ...runs(9, 1)],
      end,
    );
    expect(result).toMatchObject({ trainingRuns: 30, validationRuns: 39 });
  });

  it("keeps current rates if even 28 days lack 30 training or 10 validation runs", () => {
    expect(
      calibrateRunEstimate(
        website,
        [...runs(1, 29), ...runs(29, 28), ...runs(10, 1)],
        end,
      ),
    ).toBeNull();
    expect(
      calibrateRunEstimate(
        website,
        [...runs(30, 28), ...runs(9, 1), ...runs(1, 0)],
        end,
      ),
    ).toBeNull();
  });

  it("does not retry a wider fit after the first eligible window fails to improve", () => {
    const history = [
      ...runs(40, 12),
      ...runs(30, 5, { ...sample, actualSeconds: 480, actualCredits: 120 }),
      ...runs(10, 1),
    ];
    expect(calibrateRunEstimate(website, history, end)).toBeNull();
  });

  it("fits medians on the training set alone and compares against the live rates", () => {
    const history = [
      ...runs(29, 2),
      ...runs(1, 2, { ...sample, actualSeconds: 7200, actualCredits: 9000 }),
      ...runs(40, 1, { ...sample, actualSeconds: 580, actualCredits: 150 }),
    ];
    const rates = { secondsPerUnit: 540, creditsPerUnit: 140 };
    expect(calibrateRunEstimate(website, history, end)).toMatchObject(rates);
    expect(calibrateRunEstimate(rates, history, end)).toBeNull();
  });

  it("keeps the live time when fewer runs hit the displayed band despite lower absolute error", () => {
    // 7 minutes is on the old 7–9 minute boundary. It misses 8–10 minutes.
    const validation = [420, 540, 990].flatMap((actualSeconds) => {
      return runs(4, 1, { ...sample, actualSeconds });
    });
    expect(
      calibrateRunEstimate(website, [...runs(30, 2), ...validation], end),
    ).toMatchObject({
      secondsPerUnit: 480,
      creditsPerUnit: 140,
    });
  });

  it("can improve time alone and rejects ties for each metric", () => {
    const training = runs(30, 2);
    expect(
      calibrateRunEstimate(
        website,
        [...training, ...runs(10, 1, { ...sample, actualCredits: 120 })],
        end,
      ),
    ).toMatchObject({
      secondsPerUnit: 540,
      creditsPerUnit: 120,
    });
    expect(
      calibrateRunEstimate(
        website,
        [
          ...training,
          ...runs(10, 1, { ...sample, actualSeconds: 510, actualCredits: 130 }),
        ],
        end,
      ),
    ).toBeNull();
  });

  it("fits slides using settled image costs even when the requested count was wrong", () => {
    const deck = {
      kind: "presentation" as const,
      pages: 10,
      images: 3,
      actualSeconds: 560,
      actualCredits: 194,
      imageCredits: 84,
    };
    const rates = calibrateRunEstimate(
      INITIAL_RUN_ESTIMATE_RATES.presentation,
      [
        ...runs(30, 2, deck),
        ...runs(10, 1, {
          ...deck,
          pages: 6,
          images: 4,
          actualSeconds: 360,
          actualCredits: 74,
          imageCredits: 0,
        }),
      ],
      end,
    );
    expect(rates).toMatchObject({ creditsPerUnit: 9 });
    if (rates) {
      expect(
        predictRunEstimate({ ...deck, pages: 6, images: 4 }, rates, 42),
      ).toEqual({
        estimatedSecondsLow: 96,
        estimatedSeconds: 120,
        estimatedSecondsHigh: 210,
        estimatedCredits: 242,
      });
    }
  });

  it("excludes unrequested images during both training and validation", () => {
    const document = {
      ...sample,
      kind: "document" as const,
      actualSeconds: 300,
      actualCredits: 122,
      imageCredits: 42,
    };
    const history = [
      ...runs(30, 2, document),
      ...runs(10, 1, { ...document, actualCredits: 481, imageCredits: 401 }),
    ];
    // Scoring against the full 481 would prefer the current 100 over 80.
    expect(
      calibrateRunEstimate(INITIAL_RUN_ESTIMATE_RATES.document, history, end),
    ).toMatchObject({ creditsPerUnit: 80 });
  });

  it("keeps the per-run base when only image timing improves", () => {
    const image = {
      kind: "image" as const,
      pages: null,
      images: 2,
      actualSeconds: 414,
      actualCredits: 175,
      imageCredits: 160,
    };
    const rates = calibrateRunEstimate(
      INITIAL_RUN_ESTIMATE_RATES.image,
      [
        ...runs(30, 2, image),
        ...runs(10, 1, {
          ...image,
          images: 1,
          actualSeconds: 210,
          actualCredits: 95,
          imageCredits: 80,
        }),
      ],
      end,
    );
    expect(rates).toMatchObject({ secondsPerUnit: 210, creditsPerUnit: 15 });
    if (rates) {
      expect(predictRunEstimate(image, rates, 42)).toEqual({
        estimatedSeconds: 420,
        estimatedCredits: 99,
      });
      expect(predictRunEstimate(image, rates, 80).estimatedCredits).toBe(175);
    }
    expect(runEstimateMinuteRange({ estimatedSeconds: 210 })).toEqual({
      low: 3,
      high: 5,
    });
  });

  it("calibrates the Okou base once per run independently of image count and price", () => {
    const image = {
      ...sample,
      kind: "image" as const,
      images: 2,
      actualSeconds: 300,
      actualCredits: 199,
      imageCredits: 160,
    };
    const validation = {
      ...image,
      images: 1,
      actualSeconds: 150,
      actualCredits: 440,
      imageCredits: 401,
    };
    const rates = calibrateRunEstimate(
      INITIAL_RUN_ESTIMATE_RATES.image,
      [...runs(30, 2, image), ...runs(10, 1, validation)],
      end,
    );
    expect(rates).toMatchObject({ secondsPerUnit: 150, creditsPerUnit: 39 });
    if (rates) {
      expect(predictRunEstimate({ ...image, images: 3 }, rates, 42)).toEqual({
        estimatedSeconds: 450,
        estimatedCredits: 165,
      });
    }
  });

  it("rejects an image base that only looks better against the full bill", () => {
    const image = {
      ...sample,
      kind: "image" as const,
      images: 1,
      actualSeconds: 150,
      actualCredits: 81,
      imageCredits: 42,
    };
    // The held-out base is still 15 despite a much higher image price.
    expect(
      calibrateRunEstimate(
        INITIAL_RUN_ESTIMATE_RATES.image,
        [
          ...runs(30, 2, image),
          ...runs(10, 1, { ...image, actualCredits: 416, imageCredits: 401 }),
        ],
        end,
      ),
    ).toBeNull();
  });

  it("scores against the rounded chat interval, including the short-task upper bound", () => {
    expect(runEstimateMinuteRange({ estimatedSeconds: 40 })).toEqual({
      low: 0,
      high: 2,
    });
    expect(runEstimateMinuteRange({ estimatedSeconds: 320 })).toEqual({
      low: 5,
      high: 7,
    });
  });
});
