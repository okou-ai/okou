import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { renameArtifact$ } from "../services/artifact-catalog.service";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";
import { artifactContentEditRoutes } from "./artifact-content-edits";
import { command, computed } from "ccstate";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  addArtifactShare$,
  addArtifactEmailInvitation$,
  changeArtifactEmailInvitation$,
  mutateArtifactShare$,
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

const setNoStore$ = command(({ set }, noReferrer?: boolean) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  if (noReferrer) {
    set(setResHeader$, "Referrer-Policy", "no-referrer");
  }
});

function okOrNotFound<T>(body: T | null, message = "Artifact not found") {
  return body ? { status: 200 as const, body } : notFound(message);
}

const getVisibility$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setNoStore$, true);
  const { userId, orgId } = get(organizationAuthContext$);
  const { artifactId } = get(
    pathParamsOf(artifactAccessContract.getVisibility),
  );
  return okOrNotFound(
    await set(getArtifactVisibility$, { artifactId, userId, orgId }, signal),
  );
});

const updateVisibility$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setNoStore$, true);
  const { userId, orgId } = get(organizationAuthContext$);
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
    { artifactId, userId, orgId, ...parsed.data },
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
  set(setNoStore$);
  const { userId, orgId } = get(organizationAuthContext$);
  const { artifactId } = get(pathParamsOf(artifactAccessContract.listShares));
  return okOrNotFound(
    await set(listArtifactShares$, { artifactId, userId, orgId }, signal),
  );
});

const searchShareAccounts$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setNoStore$);
    const { userId, orgId } = get(organizationAuthContext$);
    const { artifactId } = get(
      pathParamsOf(artifactAccessContract.searchShareAccounts),
    );
    const target = await set(
      resolveOwnedArtifactAccessTarget$,
      { artifactId, userId, orgId },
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
      { userId, orgId, kind: "search" },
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
          return account.userId !== userId;
        }),
      },
    };
  },
);

const addShare$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setNoStore$);
  const { userId, orgId } = get(organizationAuthContext$);
  const { artifactId } = get(pathParamsOf(artifactAccessContract.addShare));
  const input = await get(bodyResultOf(artifactAccessContract.addShare));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const target = await set(
    resolveOwnedArtifactAccessTarget$,
    { artifactId, userId, orgId },
    signal,
  );
  if (!target || target.targetKind === "legacy-html-deployment") {
    return notFound("Artifact not found");
  }
  if ("userId" in input.data && input.data.userId === userId) {
    return badRequestMessage("You already own this artifact");
  }
  const recipientKey =
    "userId" in input.data
      ? `user:${input.data.userId}`
      : `email:${input.data.email}`;
  const limited = await set(
    sharingAdmission$,
    { userId, orgId, kind: "user-share", recipientKey },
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
        userId,
        orgId,
        email: input.data.email,
        role: input.data.role,
      },
      signal,
    );
    if (!pending) {
      return notFound("Artifact not found");
    }
    if (pending.email) {
      await set(sendEmail$, pending.email, signal);
    }
    return { status: 202 as const, body: { invitation: pending.invitation } };
  }
  if (recipient.userId === userId) {
    return badRequestMessage("You already own this artifact");
  }
  const result = await set(
    addArtifactShare$,
    { artifactId, userId, orgId, recipient, role: input.data.role },
    signal,
  );
  if (result.status === "self") {
    return badRequestMessage("You already own this artifact");
  }
  if (result.status === "not_found") {
    return notFound("Artifact not found");
  }
  if (result.invitation) {
    await set(sendEmail$, result.invitation, signal);
  }
  return { status: 200 as const, body: { share: result.share } };
});

const removeShare$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setNoStore$);
  const { userId, orgId } = get(organizationAuthContext$);
  const { artifactId, userId: targetUserId } = get(
    pathParamsOf(artifactAccessContract.removeShare),
  );
  return okOrNotFound(
    await set(
      removeArtifactShare$,
      { artifactId, userId, orgId, targetUserId },
      signal,
    ),
    "Artifact share not found",
  );
});

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);
const rename$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const features = await get(featureContext$);
  signal.throwIfAborted();
  if (!isFeatureEnabled(FeatureSwitchKey.ArtifactRename, features)) {
    return notFound("Not found");
  }
  const body = await get(bodyResultOf(artifactAccessContract.rename));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const suspended = await set(rejectSuspendedOrg$, orgId, signal);
  if (suspended) {
    return suspended;
  }
  const updated = await set(
    renameArtifact$,
    {
      ...get(pathParamsOf(artifactAccessContract.rename)),
      orgId,
      userId,
      title: body.data.title,
    },
    signal,
  );
  return updated
    ? { status: 200 as const, body: updated }
    : notFound("Artifact not found");
});

const artifactAuth = {
  requireOrganization: true,
  agentAccess: true,
} as const;

export const artifactAccessRoutes: readonly RouteEntry[] = [
  ...artifactContentEditRoutes,
  {
    route: artifactAccessContract.rename,
    handler: authRoute({ requireOrganization: true }, rename$),
  },
  {
    route: artifactAccessContract.getVisibility,
    handler: authRoute(artifactAuth, getVisibility$),
  },
  {
    route: artifactAccessContract.updateVisibility,
    handler: authRoute(artifactAuth, updateVisibility$),
  },
  {
    route: artifactAccessContract.listShares,
    handler: authRoute(artifactAuth, listShares$),
  },
  {
    route: artifactAccessContract.searchShareAccounts,
    handler: authRoute(artifactAuth, searchShareAccounts$),
  },
  {
    route: artifactAccessContract.addShare,
    handler: authRoute(artifactAuth, addShare$),
  },
  {
    route: artifactAccessContract.updateShareRole,
    handler: authRoute(
      artifactAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        const { userId, orgId } = get(organizationAuthContext$);
        const { artifactId, userId: targetUserId } = get(
          pathParamsOf(artifactAccessContract.updateShareRole),
        );
        const parsed = await get(
          bodyResultOf(artifactAccessContract.updateShareRole),
        );
        signal.throwIfAborted();
        if (!parsed.ok) {
          return parsed.response;
        }
        return okOrNotFound(
          await set(
            mutateArtifactShare$,
            { artifactId, userId, orgId, targetUserId, role: parsed.data.role },
            signal,
          ),
          "Share not found",
        );
      }),
    ),
  },
  {
    route: artifactAccessContract.updateInvitationRole,
    handler: authRoute(
      artifactAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setNoStore$);
        const { userId, orgId } = get(organizationAuthContext$);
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
        return okOrNotFound(
          await set(
            changeArtifactEmailInvitation$,
            { ...params, userId, orgId, role: input.data.role },
            signal,
          ),
          "Invitation changed; reload before editing",
        );
      }),
    ),
  },
  {
    route: artifactAccessContract.removeInvitation,
    handler: authRoute(
      artifactAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setNoStore$);
        const { userId, orgId } = get(organizationAuthContext$);
        const params = get(
          pathParamsOf(artifactAccessContract.removeInvitation),
        );
        const removed = await set(
          changeArtifactEmailInvitation$,
          { ...params, userId, orgId },
          signal,
        );
        return okOrNotFound(
          removed ? { removed: params.invitationId } : null,
          "Invitation changed; reload before revoking",
        );
      }),
    ),
  },
  {
    route: artifactAccessContract.removeShare,
    handler: authRoute(artifactAuth, removeShare$),
  },
];
