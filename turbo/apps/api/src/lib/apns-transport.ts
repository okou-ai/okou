export const APNS_TIMEOUT_MS = 5000;
const APNS_FETCH_MS_HEADER = "x-okou-apns-fetch-ms";

export interface SignedApnsNotification {
  readonly environment: "production" | "sandbox";
  readonly deviceToken: string;
  readonly notificationId: string;
  readonly payload: string;
  readonly jwt: string;
  readonly id: string;
  readonly expiration: string;
}

/** An older transport can return the same response without this measurement. */
export function apnsFetchMs(response: Response): number | undefined {
  const raw = response.headers.get(APNS_FETCH_MS_HEADER);
  if (raw === null || !/^\d+$/u.test(raw)) {
    return undefined;
  }
  const ms = Number(raw);
  return ms <= APNS_TIMEOUT_MS ? ms : undefined;
}

/** One Apple request. Never follow a redirect with a signed notification. */
export async function postApnsNotification(
  notification: SignedApnsNotification,
  signal: AbortSignal,
): Promise<Response> {
  if (!/^(?:[0-9a-f]{2}){32,256}$/u.test(notification.deviceToken)) {
    throw new TypeError("Invalid APNs device token");
  }
  const origin =
    notification.environment === "production"
      ? "https://api.push.apple.com"
      : "https://api.sandbox.push.apple.com";
  const url = `${origin}/3/device/${notification.deviceToken}`;
  const started = performance.now();
  const response = await fetch(url, {
    method: "POST",
    headers: {
      authorization: `bearer ${notification.jwt}`,
      "content-type": "application/json",
      "apns-topic": "ai.okou.ios",
      "apns-push-type": "alert",
      "apns-priority": "10",
      "apns-expiration": notification.expiration,
      "apns-collapse-id": notification.notificationId,
      "apns-id": notification.id,
    },
    body: notification.payload,
    redirect: "manual",
    signal,
  });
  // Keep the RPC response streaming. Only the private transport can time the
  // Apple fetch, and its device URLs must never enter Worker traces.
  const fetchMs = Math.round(performance.now() - started);
  const timed = new Response(response.body, response);
  timed.headers.set(APNS_FETCH_MS_HEADER, String(fetchMs));
  return timed;
}
