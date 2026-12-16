import { http, HttpResponse } from "msw";
import { server } from "../../../../mocks/server";
import { command, state } from "ccstate";

import { getApiTestMocks } from "../../../../__tests__/mocks";

interface SeedOrgMembershipValues {
  readonly orgId: string;
  readonly userId: string;
  readonly slug?: string;
  readonly name?: string;
  readonly role?: "admin" | "member";
  /**
   * The immutable Clerk membership id. Reseeding the same pair with a new id
   * is how a test expresses a member leaving and rejoining.
   */
  readonly membershipId?: string;
  /**
   * The member's Clerk email addresses. Clerk's organization membership list
   * filters by them when a caller passes `emailAddress`.
   */
  readonly emailAddresses?: readonly string[];
}

export interface OrgMembershipFixture {
  readonly orgId: string;
  readonly userId: string;
}

interface MockMembership {
  readonly orgId: string;
  readonly userId: string;
  readonly slug: string;
  readonly name: string;
  readonly role: "admin" | "member";
  readonly membershipId: string;
  readonly emailAddresses: readonly string[];
}

const orgMemberships$ = state<readonly MockMembership[]>([]);

function clerkRole(role: "admin" | "member"): "org:admin" | "org:member" {
  return role === "admin" ? "org:admin" : "org:member";
}

function clerkMembership(membership: MockMembership) {
  return {
    id: membership.membershipId,
    role: clerkRole(membership.role),
    organization: {
      id: membership.orgId,
      slug: membership.slug,
      name: membership.name,
    },
    publicUserData: { userId: membership.userId },
    createdAt: Date.parse("2026-01-01T00:00:00.000Z"),
  };
}

/** The lower-cased `emailAddress` filter of a membership-list request, if any. */
function emailAddressFilter(args: unknown): readonly string[] | null {
  if (
    typeof args !== "object" ||
    args === null ||
    !("emailAddress" in args) ||
    !Array.isArray(args.emailAddress)
  ) {
    return null;
  }
  return args.emailAddress
    .filter((email): email is string => {
      return typeof email === "string";
    })
    .map((email) => {
      return email.toLowerCase();
    });
}

function installMembershipMocks(memberships: readonly MockMembership[]): void {
  const mocks = getApiTestMocks();
  if (mocks.clerk.directoryHttp("memberships")) {
    installDirectoryHttp(memberships);
    return;
  }
  mocks.clerk.users.getOrganizationMembershipList.mockImplementation(
    (args: unknown) => {
      const userId =
        typeof args === "object" &&
        args !== null &&
        "userId" in args &&
        typeof args.userId === "string"
          ? args.userId
          : "";
      return Promise.resolve({
        data: memberships
          .filter((membership) => {
            return membership.userId === userId;
          })
          .map(clerkMembership),
      });
    },
  );
  mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
    (args: unknown) => {
      const organizationId =
        typeof args === "object" &&
        args !== null &&
        "organizationId" in args &&
        typeof args.organizationId === "string"
          ? args.organizationId
          : "";
      const queriedEmails = emailAddressFilter(args);
      return Promise.resolve({
        data: memberships
          .filter((membership) => {
            return (
              membership.orgId === organizationId &&
              (queriedEmails === null ||
                membership.emailAddresses.some((email) => {
                  return queriedEmails.includes(email.toLowerCase());
                }))
            );
          })
          .map(clerkMembership),
      });
    },
  );
  mocks.clerk.organizations.getOrganization.mockImplementation(
    (args: unknown) => {
      const organizationId =
        typeof args === "object" &&
        args !== null &&
        "organizationId" in args &&
        typeof args.organizationId === "string"
          ? args.organizationId
          : "";
      const membership = memberships.find((candidate) => {
        return candidate.orgId === organizationId;
      });
      return Promise.resolve({
        id: organizationId,
        slug: membership?.slug ?? `org-${organizationId.slice(-8)}`,
        name: membership?.name ?? "",
        createdBy: membership?.userId ?? null,
        maxAllowedMemberships: 3,
      });
    },
  );
}

function installDirectoryHttp(memberships: readonly MockMembership[]) {
  const base = "https://api.clerk.com/v1";
  function organization(member: MockMembership) {
    return {
      object: "organization",
      id: member.orgId,
      name: member.name,
      slug: member.slug,
      created_by: member.userId,
      created_at: Date.parse("2026-01-01T00:00:00Z"),
      max_allowed_memberships: 3,
    };
  }
  function page(entries: readonly MockMembership[]) {
    const data = entries.map((member) => {
      return {
        object: "organization_membership",
        id: member.membershipId,
        role: clerkRole(member.role),
        created_at: Date.parse("2026-01-01T00:00:00Z"),
        organization: organization(member),
        public_user_data: {
          user_id: member.userId,
          identifier: member.emailAddresses[0] ?? member.userId,
        },
      };
    });
    return HttpResponse.json({ data, total_count: data.length });
  }
  server.use(
    http.get(`${base}/users/:userId/organization_memberships`, ({ params }) => {
      return page(
        memberships.filter((entry) => {
          return entry.userId === params.userId;
        }),
      );
    }),
    http.get(
      `${base}/organizations/:orgId/memberships`,
      ({ params, request }) => {
        const query = new URL(request.url).searchParams;
        const ids = query.getAll("user_id");
        const emails = query.getAll("email_address").map((email) => {
          return email.toLowerCase();
        });
        return page(
          memberships.filter((entry) => {
            return (
              entry.orgId === params.orgId &&
              (!ids.length || ids.includes(entry.userId)) &&
              (!emails.length ||
                entry.emailAddresses.some((email) => {
                  return emails.includes(email.toLowerCase());
                }))
            );
          }),
        );
      },
    ),
    http.get(`${base}/organizations/:orgId`, ({ params }) => {
      const member = memberships.find((entry) => {
        return entry.orgId === params.orgId;
      });
      return member
        ? HttpResponse.json(organization(member))
        : new HttpResponse(null, { status: 404 });
    }),
  );
}

export const seedOrgMembership$ = command(
  (
    { get, set },
    values: SeedOrgMembershipValues,
    signal: AbortSignal,
  ): Promise<OrgMembershipFixture> => {
    const membership: MockMembership = {
      orgId: values.orgId,
      userId: values.userId,
      slug: values.slug ?? `org-${values.orgId.slice(-8)}`,
      name: values.name ?? "",
      role: values.role ?? "member",
      membershipId:
        values.membershipId ??
        `orgmem_${values.orgId.slice(-8)}_${values.userId.slice(-8)}`,
      emailAddresses: values.emailAddresses ?? [],
    };
    const memberships = [
      ...get(orgMemberships$).filter((candidate) => {
        return (
          candidate.orgId !== values.orgId || candidate.userId !== values.userId
        );
      }),
      membership,
    ];
    set(orgMemberships$, memberships);
    installMembershipMocks(memberships);
    signal.throwIfAborted();
    return Promise.resolve({ orgId: values.orgId, userId: values.userId });
  },
);

export const deleteOrgMembership$ = command(
  (
    { get, set },
    fixture: OrgMembershipFixture,
    signal: AbortSignal,
  ): Promise<void> => {
    const memberships = get(orgMemberships$).filter((candidate) => {
      return (
        candidate.orgId !== fixture.orgId || candidate.userId !== fixture.userId
      );
    });
    set(orgMemberships$, memberships);
    installMembershipMocks(memberships);
    signal.throwIfAborted();
    return Promise.resolve();
  },
);
