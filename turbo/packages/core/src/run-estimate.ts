import type { ChatThreadRunEstimate } from "@okouai/api-contracts/contracts/chat-threads";

export type RunEstimateWorkload = Pick<
  ChatThreadRunEstimate,
  "kind" | "pages" | "images"
>;

interface RunEstimateRates {
  readonly secondsPerUnit: number;
  /** Base credits only. Image generation is priced separately at launch. */
  readonly creditsPerUnit: number;
}

// Change this key when the formula or its fixed terms change. Older versions
// stay attached to the predictions originally shown to users.
export const RUN_ESTIMATE_BASELINE = "2026-12-14-v4";

export const INITIAL_RUN_ESTIMATE_RATES: Readonly<
  Record<RunEstimateWorkload["kind"], RunEstimateRates>
> = {
  presentation: { secondsPerUnit: 40, creditsPerUnit: 7 },
  image: { secondsPerUnit: 150, creditsPerUnit: 0 },
  document: { secondsPerUnit: 300, creditsPerUnit: 100 },
  report: { secondsPerUnit: 420, creditsPerUnit: 110 },
  website: { secondsPerUnit: 480, creditsPerUnit: 120 },
};

function estimateTerms({ kind, pages, images }: RunEstimateWorkload) {
  const units = kind === "presentation" ? pages : kind === "image" ? images : 1;
  if (!units) {
    throw new Error("An estimate requires a positive unit count");
  }
  if (kind === "image") {
    return { units, fixedSeconds: 0, fixedCredits: 15 };
  }
  return {
    units,
    fixedSeconds: images > 0 ? 60 : 0,
    fixedCredits: kind === "presentation" ? 20 : 0,
  };
}

function predictBase(workload: RunEstimateWorkload, rates: RunEstimateRates) {
  const { units, fixedSeconds, fixedCredits } = estimateTerms(workload);
  return {
    estimatedSeconds: fixedSeconds + units * rates.secondsPerUnit,
    baseCredits: fixedCredits + units * rates.creditsPerUnit,
  };
}

export function predictRunEstimate(
  workload: RunEstimateWorkload,
  rates: RunEstimateRates,
  creditsPerImage: number,
) {
  const { estimatedSeconds, baseCredits } = predictBase(workload, rates);
  return {
    estimatedSeconds,
    estimatedCredits: baseCredits + workload.images * creditsPerImage,
  };
}

/** Use the exact band shown in chat when scoring a held-out run. */
export function runEstimateMinuteRange({
  kind,
  estimatedSeconds,
}: Pick<ChatThreadRunEstimate, "kind" | "estimatedSeconds">) {
  const minutes = estimatedSeconds / 60;
  const center = kind === "image" ? minutes : Math.ceil(minutes);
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

function median(values: number[]): number {
  values.sort((a, b) => {
    return a - b;
  });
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
    if (sample.kind !== "image") {
      creditsError += Math.abs(
        prediction.baseCredits - actualBaseCredits(sample),
      );
    }
    const { low, high } = runEstimateMinuteRange({
      kind: sample.kind,
      estimatedSeconds: prediction.estimatedSeconds,
    });
    if (sample.actualSeconds >= low * 60 && sample.actualSeconds <= high * 60) {
      hits++;
    }
  }
  return { secondsError, creditsError, hits };
}

const DAY_MS = 24 * 60 * 60 * 1000;
export const RUN_ESTIMATE_HISTORY_DAYS = 28;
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
    if (training.length >= 30 && validation.length >= 10) {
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
    const { units, fixedSeconds, fixedCredits } = estimateTerms(sample);
    seconds.push((sample.actualSeconds - fixedSeconds) / units);
    if (!isImage) {
      credits.push((actualBaseCredits(sample) - fixedCredits) / units);
    }
  }
  // Preserve half-minute image labels and avoid a negative display bound.
  const step = isImage ? 30 : 1;
  const secondsPerUnit = Math.round(median(seconds) / step) * step;
  const creditsPerUnit = isImage
    ? current.creditsPerUnit
    : Math.round(median(credits));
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
  const acceptTime =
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
