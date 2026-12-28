import { isObject, requestJson, RunnerApiError } from "./api-response";
import {
  type ClerkTestRole,
  currentClerkTestOwner,
  parseClerkTestOrganizationMetadata,
} from "./clerk-api";

const CLERK_API = "https://api.clerk.com/v1";

export async function createRunnerSession(
  secretKey: string,
  role: ClerkTestRole,
  organizationId: string,
) {
  const headers = {
    Authorization: `Bearer ${secretKey}`,
    "Clerk-API-Version": "2026-05-12",
    "Content-Type": "application/json",
  };
  // runner-account.ts creates each organization with the runner as creator.
  // Match the private CI marker before opening a session for that user.
  const expected = currentClerkTestOwner(role);
  const organization = await requestJson(
    "read Clerk runner organization",
    `${CLERK_API}/organizations/${organizationId}`,
    { headers },
  );
  if (!isObject(organization) || organization.id !== organizationId) {
    throw new RunnerApiError("Clerk returned the wrong runner organization");
  }
  const owner = parseClerkTestOrganizationMetadata(
    organization.private_metadata,
  );
  const memberId = organization.created_by;
  if (
    owner?.jobRef !== expected.jobRef ||
    owner.generation !== expected.generation ||
    owner.role !== expected.role ||
    typeof memberId !== "string" ||
    !/^user_[a-zA-Z0-9_]+$/.test(memberId)
  ) {
    throw new RunnerApiError("Clerk runner organization ownership mismatch");
  }

  const session = await requestJson(
    "create Clerk runner session",
    `${CLERK_API}/sessions`,
    {
      method: "POST",
      headers,
      body: JSON.stringify({
        user_id: memberId,
        active_organization_id: organizationId,
      }),
    },
  );
  if (
    !isObject(session) ||
    typeof session.id !== "string" ||
    !/^sess_[a-zA-Z0-9_]+$/.test(session.id) ||
    session.status !== "active" ||
    session.user_id !== memberId ||
    session.last_active_organization_id !== organizationId
  ) {
    throw new RunnerApiError(
      "Clerk did not activate the expected runner session",
    );
  }

  const token = await requestJson(
    "issue Clerk runner session token",
    `${CLERK_API}/sessions/${session.id}/tokens`,
    {
      method: "POST",
      headers,
      // Cover webhook delivery and entitlement polling without a browser refresh.
      body: JSON.stringify({ expires_in_seconds: 300 }),
    },
  );
  if (!isObject(token) || typeof token.jwt !== "string" || !token.jwt) {
    throw new RunnerApiError("Clerk returned no runner session token");
  }
  return { memberId, clerkSessionToken: token.jwt };
}
