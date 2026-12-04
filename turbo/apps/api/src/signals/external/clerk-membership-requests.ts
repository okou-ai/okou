import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { array, number, object, string, type infer as zInfer } from "zod";

import { env } from "../../lib/env";
import {
  safeJsonParse,
  settle,
  startUntrackedBestEffortCleanup,
} from "../utils";
import {
  ClerkRateLimitError,
  hasClerkMembershipQuotaError,
  createClerkReadContext,
  retryClerkRead,
  type ClerkReadContext,
} from "./clerk";

const CLERK_API_BASE = "https://api.clerk.com/v1";

const membershipRequestDataSchema = object({
  id: string(),
  public_user_data: object({ user_id: string().min(1) }),
  created_at: number(),
});

const clerkMembershipRequestsResponseSchema = object({
  data: array(membershipRequestDataSchema),
});

const clerkErrorsSchema = object({ errors: array(object({ code: string() })) });

type ClerkMembershipRequestData = zInfer<typeof membershipRequestDataSchema>;

function cancelUnusedResponseBody(response: Response): void {
  if (response.body) {
    startUntrackedBestEffortCleanup(response.body.cancel());
  }
}

/**
 * Fetch pending membership requests for an organization.
 *
 * Clerk's backend SDK does not expose a typed method for this endpoint, so we
 * call the REST API directly and validate the response shape with zod.
 *
 * Returns [] when Clerk responds 404 (the membership_requests feature is not
 * enabled for the org). Throws on any other non-OK response.
 */
async function requestClerkMembershipRequests(
  orgId: string,
  signal: AbortSignal,
): Promise<readonly ClerkMembershipRequestData[]> {
  const secretKey = env("CLERK_SECRET_KEY");
  const result = await settle(
    accept(
      fetch(
        `${CLERK_API_BASE}/organizations/${orgId}/membership_requests?status=pending`,
        {
          headers: { Authorization: `Bearer ${secretKey}` },
          signal,
        },
      ),
      [200, 404, 429],
    ),
    signal,
  );
  if (!result.ok) {
    if (result.error instanceof HttpStatusError) {
      cancelUnusedResponseBody(result.error.response);
    }
    throw result.error;
  }
  const res = result.value;
  if (res.status === 404) {
    cancelUnusedResponseBody(res);
    return [];
  }
  if (res.status === 429) {
    cancelUnusedResponseBody(res);
    throw new ClerkRateLimitError(
      `Failed to fetch membership requests for org ${orgId}: HTTP 429`,
      Number(res.headers.get("Retry-After")),
    );
  }
  const body = clerkMembershipRequestsResponseSchema.parse(await res.json());
  return body.data;
}

export async function fetchClerkMembershipRequests(
  orgId: string,
  context: ClerkReadContext = createClerkReadContext(),
  signal: AbortSignal = new AbortController().signal,
): Promise<readonly ClerkMembershipRequestData[]> {
  return await retryClerkRead(
    () => {
      return requestClerkMembershipRequests(orgId, signal);
    },
    context,
    signal,
  );
}

export async function acceptClerkMembershipRequest(args: {
  readonly orgId: string;
  readonly requestId: string;
}): Promise<
  | { readonly ok: true }
  | { readonly ok: false; readonly memberLimitReached?: boolean }
> {
  const secretKey = env("CLERK_SECRET_KEY");
  const responseResult = await settle(
    accept(
      fetch(
        `${CLERK_API_BASE}/organizations/${args.orgId}/membership_requests/${args.requestId}/accept`,
        { method: "POST", headers: { Authorization: `Bearer ${secretKey}` } },
      ),
      [200, 201, 204, 403],
    ),
  );
  if (!responseResult.ok) {
    const error = responseResult.error;
    if (!(error instanceof HttpStatusError)) {
      throw error;
    }
    cancelUnusedResponseBody(error.response);
    return { ok: false };
  }
  const res = responseResult.value;
  if (res.status === 403) {
    const body = clerkErrorsSchema.safeParse(safeJsonParse(await res.text()));
    return {
      ok: false,
      memberLimitReached:
        body.success && hasClerkMembershipQuotaError(body.data.errors),
    };
  }
  cancelUnusedResponseBody(res);
  return { ok: true };
}

export async function rejectClerkMembershipRequest(args: {
  readonly orgId: string;
  readonly requestId: string;
}): Promise<{ readonly ok: boolean }> {
  const secretKey = env("CLERK_SECRET_KEY");
  const responseResult = await settle(
    accept(
      fetch(
        `${CLERK_API_BASE}/organizations/${args.orgId}/membership_requests/${args.requestId}/reject`,
        { method: "POST", headers: { Authorization: `Bearer ${secretKey}` } },
      ),
      [200, 201, 204],
    ),
  );
  if (!responseResult.ok) {
    const error = responseResult.error;
    if (!(error instanceof HttpStatusError)) {
      throw error;
    }
    cancelUnusedResponseBody(error.response);
    return { ok: false };
  }
  const res = responseResult.value;
  cancelUnusedResponseBody(res);
  return { ok: true };
}
