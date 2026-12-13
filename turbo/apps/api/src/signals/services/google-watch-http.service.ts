import { accept, HttpStatusError } from "@okouai/connectors/accept";
import type { ZodType } from "zod";

import { settle, tapError } from "../utils";

export type GoogleWatchResult<T> =
  | { readonly kind: "ok"; readonly value: T }
  | {
      readonly kind: "error";
      readonly status: number;
      readonly message: string;
    };

// Preserve HTTP error bodies for the provider to interpret. Unexpected
// successes and transport failures follow the caller's own failure policy.
export async function googleWatchResponse(
  accessToken: string,
  url: string,
  init: RequestInit,
  statuses: readonly [number, ...number[]],
): Promise<Response> {
  const result = await settle(
    accept(
      fetch(url, {
        ...init,
        headers: {
          Authorization: `Bearer ${accessToken}`,
          "Content-Type": "application/json",
          ...init.headers,
        },
      }),
      statuses,
    ),
  );
  if (result.ok) {
    return result.value;
  }
  if (result.error instanceof HttpStatusError && result.error.status >= 300) {
    return result.error.response;
  }
  throw result.error;
}

function createWatchJsonReader(source: "Gmail" | "Google Calendar") {
  return async function fetchWatchJson<T>(
    schema: ZodType<T>,
    accessToken: string,
    url: string,
    init: RequestInit,
    signal: AbortSignal,
  ): Promise<GoogleWatchResult<T>> {
    const response = await tapError(
      googleWatchResponse(
        accessToken,
        url,
        init,
        source === "Gmail" ? [200, 204] : [200],
      ),
    );
    signal.throwIfAborted();
    if (!response) {
      return { kind: "error", status: 0, message: `${source} request failed` };
    }
    if (!response.ok) {
      return {
        kind: "error",
        status: response.status,
        message: await response.text(),
      };
    }
    return { kind: "ok", value: schema.parse(await response.json()) };
  };
}

export const gmailFetchJson = createWatchJsonReader("Gmail");
export const googleCalendarFetchJson = createWatchJsonReader("Google Calendar");
