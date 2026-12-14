import { artifactContentEditRoutes } from "./artifact-content-edits";
import { command, computed } from "ccstate";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import type { RouteEntry } from "../route-entry";
import {
  addArtifactShare$,
  addArtifactEmailInvitation$,
  changeArtifactEmailInvitation$,
  changeArtifactShareRole$,
  getArtifactVisibility$,
  listArtifactShares$,
  removeArtifactShare$,
  resolveOwnedArtifactAccessTarget$,
  updateArtifactVisibility$,
} from "../services/artifact-access.service";
import { sendEmail$ } from "../services/email-common.service";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import {
  artifactShareAccount,
  hostedSiteWorkspaceAccounts,
} from "../services/hosted-site-share-directory.service";
import {
  consumeHostedSiteSharingQuota$,
  type SharingQuotaRequest,
} from "../services/hosted-site-sharing-quota.service";

const searchAccounts$ = hostedSiteWorkspaceAccounts(
  computed((get) => {
    return {
      orgId: get(organizationAuthContext$).orgId,
      query:
        get(queryOf(artifactAccessContract.searchShareAccounts)).query ||
        undefined,
    };
  }),
);

const recipientAccount$ = computed(async (get) => {
  const input = await get(bodyResultOf(artifactAccessContract.addShare));
  if (!input.ok) {
    return null;
  }
  if ("userId" in input.data) {
    const user = await findClerkUser(get(clerk$), input.data.userId);
    return user ? artifactShareAccount(user) : null;
  }
  const email = input.data.email;
  const users = await get(clerk$).users.getUserList({
    emailAddress: [email],
    limit: 10,
  });
  return (
    users.data.flatMap((user) => {
      const recipient = artifactShareAccount(user, email);
      return recipient ? [recipient] : [];
    })[0] ?? null
  );
});

const sharingAdmission$ = command(
  async ({ set }, args: SharingQuotaRequest, signal: AbortSignal) => {
    const retryAfter = await set(consumeHostedSiteSharingQuota$, args, signal);
    if (retryAfter === null) {
      return null;
    }
    set(setResHeader$, "Retry-After", String(retryAfter));
    return {
      status: 429 as const,
      body: {
        error: {
          code: "RATE_LIMITED",
          message: "Too many sharing requests. Try again later.",
        },
      },
    };
  },
);

const getVisibility$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  set(setResHeader$, "Referrer-Policy", "no-referrer");
  const auth = get(organizationAuthContext$);
  const { artifactId } = get(
    pathParamsOf(artifactAccessContract.getVisibility),
  );
  const body = await set(
    getArtifactVisibility$,
    { artifactId, userId: auth.userId, orgId: auth.orgId },
    signal,
  );
  return body ? { status: 200 as const, body } : notFound("Artifact not found");
});

const updateVisibility$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  set(setResHeader$, "Referrer-Policy", "no-referrer");
  const auth = get(organizationAuthContext$);
  const { artifactId } = get(
    pathParamsOf(artifactAccessContract.updateVisibility),
  );
  const parsed = await get(
    bodyResultOf(artifactAccessContract.updateVisibility),
  );
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const result = await set(
    updateArtifactVisibility$,
    {
      artifactId,
      userId: auth.userId,
      orgId: auth.orgId,
      ...parsed.data,
    },
    signal,
  );
  if (result.status === "not_found") {
    return notFound("Artifact not found");
  }
  if (result.status === "bad_request") {
    return badRequestMessage(result.message);
  }
  if (result.status === "conflict") {
    return conflict("Artifact visibility changed; reload before editing");
  }
  return { status: 200 as const, body: result.body };
});

const listShares$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const { artifactId } = get(pathParamsOf(artifactAccessContract.listShares));
  const shares = await set(
    listArtifactShares$,
    { artifactId, userId: auth.userId, orgId: auth.orgId },
    signal,
  );
  return shares
    ? { status: 200 as const, body: shares }
    : notFound("Artifact not found");
});

const searchShareAccounts$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    const { artifactId } = get(
      pathParamsOf(artifactAccessContract.searchShareAccounts),
    );
    const target = await set(
      resolveOwnedArtifactAccessTarget$,
      { artifactId, userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    if (
      !target ||
      target.targetKind === "legacy-html-deployment" ||
      target.currentVisibility === "public"
    ) {
      return notFound("Artifact not found");
    }
    const limited = await set(
      sharingAdmission$,
      { userId: auth.userId, orgId: auth.orgId, kind: "search" },
      signal,
    );
    if (limited) {
      return limited;
    }
    const accounts = await get(searchAccounts$);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        accounts: accounts.filter((account) => {
          return account.userId !== auth.userId;
        }),
      },
    };
  },
);

const addShare$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const { artifactId } = get(pathParamsOf(artifactAccessContract.addShare));
  const input = await get(bodyResultOf(artifactAccessContract.addShare));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const target = await set(
    resolveOwnedArtifactAccessTarget$,
    { artifactId, userId: auth.userId, orgId: auth.orgId },
    signal,
  );
  if (!target || target.targetKind === "legacy-html-deployment") {
    return notFound("Artifact not found");
  }
  if ("userId" in input.data && input.data.userId === auth.userId) {
    return badRequestMessage("You already own this artifact");
  }
  const recipientKey =
    "userId" in input.data
      ? `user:${input.data.userId}`
      : `email:${input.data.email}`;
  const limited = await set(
    sharingAdmission$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      kind: "user-share",
      recipientKey,
    },
    signal,
  );
  if (limited) {
    return limited;
  }
  const recipient = await get(recipientAccount$);
  signal.throwIfAborted();
  if (!recipient) {
    if (!("email" in input.data)) {
      return badRequestMessage(
        "Recipient account is unavailable; invite the recipient by email",
      );
    }
    const pending = await set(
      addArtifactEmailInvitation$,
      {
        artifactId,
        userId: auth.userId,
        orgId: auth.orgId,
        email: input.data.email,
        role: input.data.role,
      },
      signal,
    );
    if (!pending) {
      return notFound("Artifact not found");
    }
    if (pending.email) {
      waitUntil(set(sendEmail$, pending.email, signal));
    }
    return { status: 202 as const, body: { invitation: pending.invitation } };
  }
  if (recipient.userId === auth.userId) {
    return badRequestMessage("You already own this artifact");
  }
  const result = await set(
    addArtifactShare$,
    {
      artifactId,
      userId: auth.userId,
      orgId: auth.orgId,
      recipient,
      role: input.data.role,
    },
    signal,
  );
  if (result.status === "self") {
    return badRequestMessage("You already own this artifact");
  }
  if (result.status === "not_found") {
    return notFound("Artifact not found");
  }
  if (result.invitation) {
    waitUntil(set(sendEmail$, result.invitation, signal));
  }
  return { status: 200 as const, body: { share: result.share } };
});

const removeShare$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const { artifactId, userId } = get(
    pathParamsOf(artifactAccessContract.removeShare),
  );
  const removed = await set(
    removeArtifactShare$,
    {
      artifactId,
      userId: auth.userId,
      orgId: auth.orgId,
      targetUserId: userId,
    },
    signal,
  );
  return removed
    ? { status: 200 as const, body: removed }
    : notFound("Artifact share not found");
});

const readAuth = {
  requireOrganization: true,
  requiredCapability: "artifact:read",
} as const;

const writeAuth = {
  requireOrganization: true,
  requiredCapability: "artifact:write",
} as const;

export const artifactAccessRoutes: readonly RouteEntry[] = [
  ...artifactContentEditRoutes,
  {
    route: artifactAccessContract.getVisibility,
    handler: authRoute(readAuth, getVisibility$),
  },
  {
    route: artifactAccessContract.updateVisibility,
    handler: authRoute(writeAuth, updateVisibility$),
  },
  {
    route: artifactAccessContract.listShares,
    handler: authRoute(writeAuth, listShares$),
  },
  {
    route: artifactAccessContract.searchShareAccounts,
    handler: authRoute(writeAuth, searchShareAccounts$),
  },
  {
    route: artifactAccessContract.addShare,
    handler: authRoute(writeAuth, addShare$),
  },
  {
    route: artifactAccessContract.updateShareRole,
    handler: authRoute(
      writeAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        const auth = get(organizationAuthContext$);
        const { artifactId, userId } = get(
          pathParamsOf(artifactAccessContract.updateShareRole),
        );
        const parsed = await get(
          bodyResultOf(artifactAccessContract.updateShareRole),
        );
        signal.throwIfAborted();
        if (!parsed.ok) {
          return parsed.response;
        }
        const share = await set(
          changeArtifactShareRole$,
          {
            artifactId,
            userId: auth.userId,
            orgId: auth.orgId,
            targetUserId: userId,
            role: parsed.data.role,
          },
          signal,
        );
        return share
          ? { status: 200 as const, body: share }
          : notFound("Share not found");
      }),
    ),
  },
  {
    route: artifactAccessContract.updateInvitationRole,
    handler: authRoute(
      writeAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "private, no-store");
        const auth = get(organizationAuthContext$);
        const params = get(
          pathParamsOf(artifactAccessContract.updateInvitationRole),
        );
        const input = await get(
          bodyResultOf(artifactAccessContract.updateInvitationRole),
        );
        signal.throwIfAborted();
        if (!input.ok) {
          return input.response;
        }
        const changed = await set(
          changeArtifactEmailInvitation$,
          {
            ...params,
            userId: auth.userId,
            orgId: auth.orgId,
            role: input.data.role,
          },
          signal,
        );
        return changed
          ? { status: 200 as const, body: changed }
          : notFound("Invitation changed; reload before editing");
      }),
    ),
  },
  {
    route: artifactAccessContract.removeInvitation,
    handler: authRoute(
      writeAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "private, no-store");
        const auth = get(organizationAuthContext$);
        const params = get(
          pathParamsOf(artifactAccessContract.removeInvitation),
        );
        const removed = await set(
          changeArtifactEmailInvitation$,
          {
            ...params,
            userId: auth.userId,
            orgId: auth.orgId,
          },
          signal,
        );
        return removed
          ? { status: 200 as const, body: { removed: params.invitationId } }
          : notFound("Invitation changed; reload before revoking");
      }),
    ),
  },
  {
    route: artifactAccessContract.removeShare,
    handler: authRoute(writeAuth, removeShare$),
  },
];
