import type { GooglePubSubResult } from "../services/google-pubsub.service";

export function googlePubSubResponse(
  result:
    | GooglePubSubResult
    | { readonly kind: "retryable_error"; readonly message: string },
): Response {
  switch (result.kind) {
    case "ok": {
      return Response.json({
        success: true,
        watchStates: result.watchStates,
        dispatched: result.dispatched,
        duplicates: result.duplicates,
      });
    }
    case "unauthorized": {
      return Response.json({ error: "Unauthorized" }, { status: 401 });
    }
    case "bad_request": {
      return Response.json({ error: result.message }, { status: 400 });
    }
    case "config_error":
    case "retryable_error": {
      return Response.json({ error: result.message }, { status: 503 });
    }
    case "run_error": {
      return Response.json({ error: result.message }, { status: 429 });
    }
  }
}
