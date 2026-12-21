import { WorkerEntrypoint } from "cloudflare:workers";
import type { Response as WorkerResponse } from "@cloudflare/workers-types";
import {
  APNS_TIMEOUT_MS,
  postApnsNotification,
  type SignedApnsNotification,
} from "./lib/apns-transport";

// This module runs in workerd, while the API project uses Node's globals.
declare const Response: typeof WorkerResponse;

/**
 * Private RPC only. Keep the device URL out of the API Worker's fetch spans.
 * The caller owns signing and the response. Bound the Apple request here too
 * because the caller's cancellation signal does not cross the RPC boundary.
 */
export class ApnsTransport extends WorkerEntrypoint {
  // Cloudflare requires an event handler at upload. Only RPC may send pushes.
  override fetch(): WorkerResponse {
    return new Response(null, { status: 404 });
  }

  send(notification: SignedApnsNotification): Promise<Response> {
    return postApnsNotification(
      notification,
      AbortSignal.timeout(APNS_TIMEOUT_MS),
    );
  }
}
