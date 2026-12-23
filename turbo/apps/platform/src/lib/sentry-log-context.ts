import type { Contexts, setTags, User } from "@sentry/react";

// The Promise logger also runs in workers. Keep the browser SDK out of this module.
interface SentryLoggerContext {
  readonly contexts?: Contexts;
  readonly tags?: Parameters<typeof setTags>[0];
  readonly user?: User;
}

export const SENTRY_LOG_CONTEXT = Symbol("okou.sentry-log-context");

interface SentryLogContextArgument {
  readonly [SENTRY_LOG_CONTEXT]: SentryLoggerContext;
}

export function isSentryLogContextArgument(
  value: unknown,
): value is SentryLogContextArgument {
  return (
    typeof value === "object" && value !== null && SENTRY_LOG_CONTEXT in value
  );
}

export function sentryLogContext(
  context: SentryLoggerContext,
): SentryLogContextArgument {
  return { [SENTRY_LOG_CONTEXT]: context };
}
