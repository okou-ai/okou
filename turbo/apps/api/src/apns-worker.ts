import { WorkerEntrypoint } from "cloudflare:workers";
import {
  APNS_TIMEOUT_MS,
  postApnsNotification,
  type SignedApnsNotification,
} from "./lib/apns-transport";

/**
 * Private RPC only. Keep the device URL out of the API Worker's fetch spans.
 * The caller owns signing and the response. Bound the Apple request here too
 * because the caller's cancellation signal does not cross the RPC boundary.
 */
export class ApnsTransport extends WorkerEntrypoint {
  send(notification: SignedApnsNotification): Promise<Response> {
    return postApnsNotification(
      notification,
      AbortSignal.timeout(APNS_TIMEOUT_MS),
    );
  }
}
