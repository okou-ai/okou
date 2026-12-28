import type { ChatThreadRunEstimate } from "@okouai/api-contracts/contracts/chat-threads";
import type { RunEstimateComplexityStats } from "@okouai/api-contracts/contracts/cron";

export type RunEstimateWorkload = Pick<
  ChatThreadRunEstimate,
  "kind" | "pages" | "images"
>;

interface RunEstimateRates {
  readonly secondsPerUnit: number;
  /** Base credits only. Image generation is priced separately at launch. */
  readonly creditsPerUnit: number;
}

// Bootstrap from the observed weekly totals normalized to the default eight slides.
const INITIAL_PRESENTATION_TIMING = { p20: 16, p50: 20, p90: 35 };

// Change this key when the formula or its fixed terms change. Older versions
// stay attached to the predictions originally shown to users.
export const RUN_ESTIMATE_BASELINE = "2026-12-14-v5";

export const INITIAL_RUN_ESTIMATE_RATES: Readonly<
  Record<RunEstimateWorkload["kind"], RunEstimateRates>
> = {
  presentation: {
    secondsPerUnit: INITIAL_PRESENTATION_TIMING.p50,
    creditsPerUnit: 7,
  },
  image: { secondsPerUnit: 150, creditsPerUnit: 15 },
  document: { secondsPerUnit: 300, creditsPerUnit: 100 },
  report: { secondsPerUnit: 420, creditsPerUnit: 110 },
  website: { secondsPerUnit: 480, creditsPerUnit: 120 },
};

function estimateTerms({ kind, pages, images }: RunEstimateWorkload) {
  const units = kind === "presentation" ? pages : kind === "image" ? images : 1;
  if (!units) {
    throw new Error("An estimate requires a positive unit count");
  }
  return {
    timeUnits: units,
    // Standalone images take time per image, but share one Okou model run.
    creditUnits: kind === "image" ? 1 : units,
    fixedSeconds: kind !== "image" && images > 0 ? 60 : 0,
    fixedCredits: kind === "presentation" ? 20 : 0,
  };
}

function predictBase(workload: RunEstimateWorkload, rates: RunEstimateRates) {
  const { timeUnits, creditUnits, fixedSeconds, fixedCredits } =
    estimateTerms(workload);
  return {
    estimatedSeconds: fixedSeconds + timeUnits * rates.secondsPerUnit,
    baseCredits: fixedCredits + creditUnits * rates.creditsPerUnit,
  };
}

export function predictRunEstimate(
  workload: RunEstimateWorkload,
  rates: RunEstimateRates,
  creditsPerImage: number,
  presentationTiming = INITIAL_PRESENTATION_TIMING,
) {
  const { estimatedSeconds, baseCredits } = predictBase(workload, rates);
  const estimatedCredits = baseCredits + workload.images * creditsPerImage;
  if (workload.kind === "presentation" && workload.pages) {
    // Each observation covers the whole run, including illustrations.
    return {
      estimatedSecondsLow: presentationTiming.p20 * workload.pages,
      estimatedSeconds: presentationTiming.p50 * workload.pages,
      estimatedSecondsHigh: presentationTiming.p90 * workload.pages,
      estimatedCredits,
    };
  }
  return { estimatedSeconds, estimatedCredits };
}

/** Use the exact band shown in chat when scoring a held-out run. */
export function runEstimateMinuteRange({
  estimatedSeconds,
  estimatedSecondsLow,
  estimatedSecondsHigh,
}: Pick<
  ComplexitySample,
  "estimatedSeconds" | "estimatedSecondsLow" | "estimatedSecondsHigh"
>) {
  if (
    typeof estimatedSecondsLow === "number" &&
    typeof estimatedSecondsHigh === "number"
  ) {
    return {
      low: Math.floor(estimatedSecondsLow / 60),
      high: Math.ceil(estimatedSecondsHigh / 60),
    };
  }
  const center = Math.ceil(estimatedSeconds / 60);
  return { low: center - 1, high: center + 1 };
}

export interface RunEstimateSample extends RunEstimateWorkload {
  readonly completedAt: Date;
  readonly actualSeconds: number;
  readonly actualCredits: number;
  readonly imageCredits: number;
}

// A run can generate more or fewer images than the user requested.
function actualBaseCredits(sample: RunEstimateSample) {
  return sample.actualCredits - sample.imageCredits;
}

function sortedMedian(values: readonly number[]): number {
  const left = values[Math.floor((values.length - 1) / 2)];
  const right = values[Math.floor(values.length / 2)];
  if (left === undefined || right === undefined) {
    throw new Error("Cannot fit run estimates without observations");
  }
  return (left + right) / 2;
}

function score(samples: readonly RunEstimateSample[], rates: RunEstimateRates) {
  let secondsError = 0;
  let creditsError = 0;
  let hits = 0;
  for (const sample of samples) {
    const prediction = predictBase(sample, rates);
    secondsError += Math.abs(
      prediction.estimatedSeconds - sample.actualSeconds,
    );
    creditsError += Math.abs(
      prediction.baseCredits - actualBaseCredits(sample),
    );
    const { low, high } = runEstimateMinuteRange(prediction);
    if (sample.actualSeconds >= low * 60 && sample.actualSeconds <= high * 60) {
      hits++;
    }
  }
  return { secondsError, creditsError, hits };
}

const DAY_MS = 24 * 60 * 60 * 1000;
export const RUN_ESTIMATE_HISTORY_DAYS = 28;
const MINIMUM_TRAINING_RUNS = 30;

interface PresentationTimingSample extends Pick<
  RunEstimateSample,
  "pages" | "completedAt" | "actualSeconds"
> {
  readonly kind: string;
}

/** Use the same requested (or default) slide count available at prediction time. */
export function weeklyPresentationTiming(
  samples: readonly PresentationTimingSample[],
  end: number,
) {
  const start = end - 7 * DAY_MS;
  const seconds: number[] = [];
  for (const { kind, pages, completedAt, actualSeconds } of samples) {
    const time = completedAt.getTime();
    if (
      kind === "presentation" &&
      pages &&
      pages > 0 &&
      actualSeconds > 0 &&
      time >= start &&
      time < end
    ) {
      seconds.push(actualSeconds / pages);
    }
  }
  const count = seconds.length;
  if (count < MINIMUM_TRAINING_RUNS) {
    return { samples: count, ...INITIAL_PRESENTATION_TIMING };
  }
  seconds.sort((a, b) => {
    return a - b;
  });
  // Nearest rank for the endpoints, the midpoint of the two central values for P50.
  function perPage(percentile: number) {
    const value = seconds[Math.ceil(count * percentile) - 1];
    if (value === undefined) {
      throw new Error("Missing presentation time observation");
    }
    return Math.max(1, Math.round(value));
  }
  return {
    samples: count,
    p20: perPage(0.2),
    p50: Math.max(1, Math.round(sortedMedian(seconds))),
    p90: perPage(0.9),
  };
}

const CALIBRATION_WINDOWS = [
  { days: 7, validationDays: 1 },
  { days: 14, validationDays: 3 },
  { days: RUN_ESTIMATE_HISTORY_DAYS, validationDays: 7 },
] as const;

/** Pick by sample counts alone. A rejected fit must never trigger a wider backtest. */
function selectCalibrationWindow(
  samples: readonly RunEstimateSample[],
  endMs: number,
) {
  for (const { days, validationDays } of CALIBRATION_WINDOWS) {
    const start = endMs - days * DAY_MS;
    const split = endMs - validationDays * DAY_MS;
    const training: RunEstimateSample[] = [];
    const validation: RunEstimateSample[] = [];
    for (const sample of samples) {
      const completed = sample.completedAt.getTime();
      if (completed < start || completed >= endMs) {
        continue;
      }
      const cohort = completed < split ? training : validation;
      cohort.push(sample);
    }
    if (training.length >= MINIMUM_TRAINING_RUNS && validation.length >= 10) {
      return { training, validation };
    }
  }
  return null;
}

/** Fit one kind through the last complete UTC day. Both models are scored on
 * the same holdout, so error sums and hit counts compare like means and rates. */
export function calibrateRunEstimate(
  current: RunEstimateRates,
  samples: readonly RunEstimateSample[],
  endMs: number,
) {
  const window = selectCalibrationWindow(samples, endMs);
  if (!window) {
    return null;
  }
  const { training, validation } = window;
  const isImage = training[0]?.kind === "image";

  const seconds: number[] = [];
  const credits: number[] = [];
  for (const sample of training) {
    const { timeUnits, creditUnits, fixedSeconds, fixedCredits } =
      estimateTerms(sample);
    seconds.push((sample.actualSeconds - fixedSeconds) / timeUnits);
    credits.push((actualBaseCredits(sample) - fixedCredits) / creditUnits);
  }
  // Fit image rates in 30-second steps before rounding the total for display.
  const step = isImage ? 30 : 1;
  const secondsPerUnit =
    Math.round(
      sortedMedian(
        seconds.sort((a, b) => {
          return a - b;
        }),
      ) / step,
    ) * step;
  const creditsPerUnit = Math.round(
    sortedMedian(
      credits.sort((a, b) => {
        return a - b;
      }),
    ),
  );
  const candidate = {
    secondsPerUnit:
      secondsPerUnit >= (isImage ? 60 : 1)
        ? secondsPerUnit
        : current.secondsPerUnit,
    creditsPerUnit:
      creditsPerUnit >= 0 ? creditsPerUnit : current.creditsPerUnit,
  };
  const previous = score(validation, current);
  const proposed = score(validation, candidate);
  // Presentation time has its own rolling window. Keep the existing credit validation.
  const acceptTime =
    training[0]?.kind !== "presentation" &&
    proposed.secondsError < previous.secondsError &&
    proposed.hits >= previous.hits;
  const acceptCredits = proposed.creditsError < previous.creditsError;
  if (!acceptTime && !acceptCredits) {
    return null;
  }
  return {
    trainingRuns: training.length,
    validationRuns: validation.length,
    secondsPerUnit: acceptTime
      ? candidate.secondsPerUnit
      : current.secondsPerUnit,
    creditsPerUnit: acceptCredits
      ? candidate.creditsPerUnit
      : current.creditsPerUnit,
  };
}

interface ComplexitySample extends Pick<
  RunEstimateSample,
  "completedAt" | "actualSeconds" | "actualCredits"
> {
  readonly kind: string;
  readonly paramsVersion: string;
  readonly researchComplexity: RunEstimateComplexityStats["level"];
  readonly productionComplexity: RunEstimateComplexityStats["level"];
  readonly estimatedSeconds: number;
  readonly estimatedSecondsLow?: number | null;
  readonly estimatedSecondsHigh?: number | null;
  readonly estimatedCredits: number;
}

/**
 * Compare settled runs with the original launch estimates for the last full UTC day.
 * Each dimension has its own denominator, including unlabeled runs.
 */
export function summarizeRunEstimateComplexity(
  samples: readonly ComplexitySample[],
  end: number,
) {
  const start = end - DAY_MS;
  const groups = new Map<string, RunEstimateComplexityStats>();
  for (const sample of samples) {
    const { kind, paramsVersion, actualSeconds, actualCredits } = sample;
    if (
      kind === "image" ||
      sample.completedAt.getTime() < start ||
      sample.completedAt.getTime() >= end
    ) {
      continue;
    }
    const { low, high } = runEstimateMinuteRange(sample);
    const secondsError = actualSeconds - sample.estimatedSeconds;
    const creditsError = actualCredits - sample.estimatedCredits;
    for (const dimension of ["research", "production"] as const) {
      const level = sample[`${dimension}Complexity`];
      const key = `${kind}:${paramsVersion}:${dimension}:${level}`;
      const group = groups.get(key) ?? {
        kind,
        paramsVersion,
        dimension,
        level,
        samples: 0,
        hits: 0,
        overruns: 0,
        overrunsOverMinute: 0,
        creditsOverDouble: 0,
        secondsError: 0,
        creditsError: 0,
        absoluteSecondsError: 0,
        absoluteCreditsError: 0,
      };
      group.samples++;
      if (actualSeconds >= low * 60 && actualSeconds <= high * 60) group.hits++;
      if (actualSeconds > high * 60) group.overruns++;
      if (actualSeconds > (high + 1) * 60) group.overrunsOverMinute++;
      if (actualCredits > 2 * sample.estimatedCredits)
        group.creditsOverDouble++;
      group.secondsError += secondsError;
      group.creditsError += creditsError;
      group.absoluteSecondsError += Math.abs(secondsError);
      group.absoluteCreditsError += Math.abs(creditsError);
      groups.set(key, group);
    }
  }
  return {
    day: new Date(start).toISOString().slice(0, 10),
    groups: [...groups.values()],
  };
}
