import { command, computed, type Command } from "ccstate";

import { env } from "../../lib/env";
import { authorization$ } from "../context/hono";

interface CronUnauthorizedResponse {
  readonly status: 401;
  readonly body: {
    readonly error: {
      readonly message: "Invalid cron secret";
      readonly code: "UNAUTHORIZED";
    };
  };
}

export function cronUnauthorized(): CronUnauthorizedResponse {
  return {
    status: 401,
    body: {
      error: {
        message: "Invalid cron secret",
        code: "UNAUTHORIZED",
      },
    },
  };
}

export const hasValidCronSecret$ = computed((get): boolean => {
  return get(authorization$) === `Bearer ${env("CRON_SECRET")}`;
});

export function cronRoute<TResult, TBody = TResult>(
  run$: Command<Promise<TResult>, [AbortSignal]>,
  toBody?: (result: TResult) => TBody,
  timeoutMs?: number,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }
    const workSignal =
      timeoutMs === undefined
        ? signal
        : AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]);
    const result = await set(run$, workSignal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: toBody ? toBody(result) : result,
    };
  });
}

export function cronBoundedRoute<TResult, TBody = TResult>(
  run$: Command<Promise<TResult>, [AbortSignal]>,
  toBody?: (result: TResult) => TBody,
) {
  return cronRoute(run$, toBody, 50_000);
}

export function cronSuccessRoute<
  TResult extends object,
  TBody extends object = TResult,
>(
  run$: Command<Promise<TResult>, [AbortSignal]>,
  toBody?: (result: TResult) => TBody,
) {
  return cronRoute(run$, (result) => {
    return {
      success: true as const,
      ...(toBody ? toBody(result) : result),
    };
  });
}
