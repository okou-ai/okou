import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { number, object, string } from "zod";
import { getApiTestMocks } from "../../../../__tests__/mocks";
import { server } from "../../../../mocks/server";

export function useClerkMembershipHttp() {
  getApiTestMocks().clerk.directoryHttp.mockImplementation((endpoint) => {
    return endpoint === "memberships" || endpoint === "organization";
  });
}

const organizations = "https://api.clerk.com/v1/organizations";

export function serveClerkInvitations(
  admin: { readonly orgId: string | null; readonly userId: string },
  options: { readonly trackLimit?: boolean; readonly pendingId?: string } = {},
) {
  if (!admin.orgId) {
    throw new Error("Expected an invitation workspace");
  }
  const url = `${organizations}/${admin.orgId}`;
  const created: unknown[] = [];
  const revoked: string[] = [];
  const limits: number[] = [];
  const workspace = {
    object: "organization",
    id: admin.orgId,
    created_by: admin.userId,
    name: "Invitation workspace",
    slug: `invite-${admin.orgId.slice(-8)}`,
    max_allowed_memberships: 0,
  };
  getApiTestMocks().clerk.directoryHttp.mockImplementation((endpoint) => {
    return (
      endpoint === "invitations" ||
      (endpoint === "organization" && options.trackLimit === true)
    );
  });
  if (options.trackLimit) {
    server.use(
      http.get(url, () => {
        return HttpResponse.json(workspace);
      }),
      http.patch(url, async ({ request }) => {
        const body = object({
          max_allowed_memberships: number().int().nonnegative(),
        }).parse(await request.json());
        workspace.max_allowed_memberships = body.max_allowed_memberships;
        limits.push(body.max_allowed_memberships);
        return HttpResponse.json(workspace);
      }),
    );
  }
  server.use(
    http.post(`${url}/invitations`, async ({ request }) => {
      const payload: unknown = await request.json();
      created.push(payload);
      const body = object({
        email_address: string(),
        role: string(),
        inviter_user_id: string(),
        redirect_url: string(),
      }).parse(payload);
      if (body.inviter_user_id !== admin.userId) {
        return new HttpResponse(null, { status: 403 });
      }
      return HttpResponse.json({
        object: "organization_invitation",
        id: `orginv_${randomUUID()}`,
        organization_id: admin.orgId,
        email_address: body.email_address,
        role: body.role,
        status: "pending",
      });
    }),
    http.post(`${url}/invitations/:id/revoke`, ({ params }) => {
      if (typeof params.id !== "string" || params.id !== options.pendingId) {
        return new HttpResponse(null, { status: 404 });
      }
      revoked.push(params.id);
      return HttpResponse.json({
        object: "organization_invitation",
        id: params.id,
        organization_id: admin.orgId,
        status: "revoked",
      });
    }),
  );
  return { created, revoked, limits };
}
