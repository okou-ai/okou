import { command, type Command } from "ccstate";
import {
  campaignContract,
  type CampaignDetail,
  type CampaignEmailStrategy,
  type PeopleForm,
} from "@okouai/api-contracts/contracts/campaign";
import {
  campaignEmailStrategyRefUrl,
  campaignRefUrl,
  peopleFormRefUrl,
} from "@okouai/core/campaign-workspace";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import {
  badRequestMessage,
  conflict,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { env } from "../../lib/env";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { userFeatureSwitchOverrides } from "../services/feature-switches.service";
import {
  addCampaignContacts$,
  confirmPeopleForm$,
  createCampaign$,
  createCampaignEmailStrategy$,
  createPeopleForm$,
  deleteCampaign$,
  deleteCampaignContact$,
  getCampaign$,
  getCampaignEmailStrategy$,
  getPeopleForm$,
  linkCampaignThread$,
  listCampaignEmails$,
  listCampaignSenderConnectors$,
  listCampaigns$,
  updateCampaign$,
  updateCampaignContact$,
  updateCampaignEmail$,
  updateCampaignEmailStrategy$,
  upsertCampaignEmails$,
  type CampaignMutationResult,
} from "../services/campaign.service";

function mapMutationError(
  result: Exclude<CampaignMutationResult<unknown>, { readonly kind: "ok" }>,
) {
  switch (result.kind) {
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "not_found": {
      return notFound(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
  }
}

function formResponse(result: CampaignMutationResult<PeopleForm>) {
  if (result.kind !== "ok") {
    return mapMutationError(result);
  }
  return {
    status: 200 as const,
    body: {
      formId: result.data.id,
      formUrl: peopleFormRefUrl(env("APP_URL"), result.data.id).href,
      form: result.data,
    },
  };
}

function strategyResponse(
  result: CampaignMutationResult<CampaignEmailStrategy>,
) {
  if (result.kind !== "ok") {
    return mapMutationError(result);
  }
  return {
    status: 200 as const,
    body: {
      strategyId: result.data.id,
      strategyUrl: campaignEmailStrategyRefUrl(env("APP_URL"), result.data.id)
        .href,
      emailStrategy: result.data,
    },
  };
}

function campaignResponse(result: CampaignMutationResult<CampaignDetail>) {
  if (result.kind !== "ok") {
    return mapMutationError(result);
  }
  return {
    status: 200 as const,
    body: {
      campaignId: result.data.id,
      campaignUrl: campaignRefUrl(env("APP_URL"), result.data.id).href,
      campaign: result.data,
    },
  };
}

// ---------------------------------------------------------------------------
// People Forms Handlers
// ---------------------------------------------------------------------------

const createFormBody$ = bodyResultOf(campaignContract.createForm);
const createFormInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(createFormBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(createPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  return formResponse(result);
});

const getFormParams$ = pathParamsOf(campaignContract.getForm);
const getFormInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const result = await set(getPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(getFormParams$),
  });
  signal.throwIfAborted();
  return formResponse(result);
});

const confirmFormParams$ = pathParamsOf(campaignContract.confirmForm);
const confirmFormBody$ = bodyResultOf(campaignContract.confirmForm);
const confirmFormInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(confirmFormBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(confirmPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(confirmFormParams$),
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  return formResponse(result);
});

// ---------------------------------------------------------------------------
// Sender Connectors & Email Strategies Handlers
// ---------------------------------------------------------------------------

const listSenderConnectorsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const body = await set(listCampaignSenderConnectors$, {
      orgId: auth.orgId,
      userId: auth.userId,
    });
    signal.throwIfAborted();
    return { status: 200 as const, body };
  },
);

const createEmailStrategyBody$ = bodyResultOf(
  campaignContract.createEmailStrategy,
);
const createEmailStrategyInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(createEmailStrategyBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(createCampaignEmailStrategy$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    return strategyResponse(result);
  },
);

const getEmailStrategyParams$ = pathParamsOf(campaignContract.getEmailStrategy);
const getEmailStrategyInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const result = await set(getCampaignEmailStrategy$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(getEmailStrategyParams$),
    });
    signal.throwIfAborted();
    return strategyResponse(result);
  },
);

const updateEmailStrategyParams$ = pathParamsOf(
  campaignContract.updateEmailStrategy,
);
const updateEmailStrategyBody$ = bodyResultOf(
  campaignContract.updateEmailStrategy,
);
const updateEmailStrategyInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(updateEmailStrategyBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(updateCampaignEmailStrategy$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(updateEmailStrategyParams$),
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    return strategyResponse(result);
  },
);

// ---------------------------------------------------------------------------
// Campaigns Handlers
// ---------------------------------------------------------------------------

const listCampaignsQuery$ = queryOf(campaignContract.listCampaigns);
const listCampaignsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const result = await set(listCampaigns$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(listCampaignsQuery$),
    });
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return mapMutationError(result);
    }
    return { status: 200 as const, body: { campaigns: result.data } };
  },
);

const createCampaignBody$ = bodyResultOf(campaignContract.createCampaign);
const createCampaignInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(createCampaignBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(createCampaign$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    return campaignResponse(result);
  },
);

const getCampaignParams$ = pathParamsOf(campaignContract.getCampaign);
const getCampaignInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const result = await set(getCampaign$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(getCampaignParams$),
  });
  signal.throwIfAborted();
  return campaignResponse(result);
});

const updateCampaignParams$ = pathParamsOf(campaignContract.updateCampaign);
const updateCampaignBody$ = bodyResultOf(campaignContract.updateCampaign);
const updateCampaignInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(updateCampaignBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(updateCampaign$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(updateCampaignParams$),
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    return campaignResponse(result);
  },
);

const deleteCampaignParams$ = pathParamsOf(campaignContract.deleteCampaign);
const deleteCampaignInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const result = await set(deleteCampaign$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(deleteCampaignParams$),
    });
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return mapMutationError(result);
    }
    return { status: 204 as const, body: undefined };
  },
);

const linkCampaignThreadParams$ = pathParamsOf(
  campaignContract.linkCampaignThread,
);
const linkCampaignThreadBody$ = bodyResultOf(
  campaignContract.linkCampaignThread,
);
const linkCampaignThreadInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(linkCampaignThreadBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(linkCampaignThread$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(linkCampaignThreadParams$),
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return mapMutationError(result);
    }
    return { status: 200 as const, body: result.data };
  },
);

// ---------------------------------------------------------------------------
// Contacts Handlers
// ---------------------------------------------------------------------------

const addContactsParams$ = pathParamsOf(campaignContract.addContacts);
const addContactsBody$ = bodyResultOf(campaignContract.addContacts);
const addContactsInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(addContactsBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(addCampaignContacts$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(addContactsParams$),
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  if (result.kind !== "ok") {
    return mapMutationError(result);
  }
  return { status: 200 as const, body: result.data };
});

const updateContactParams$ = pathParamsOf(campaignContract.updateContact);
const updateContactBody$ = bodyResultOf(campaignContract.updateContact);
const updateContactInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(updateContactBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(updateCampaignContact$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(updateContactParams$),
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return mapMutationError(result);
    }
    return { status: 200 as const, body: { contact: result.data } };
  },
);

const deleteContactParams$ = pathParamsOf(campaignContract.deleteContact);
const deleteContactInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const result = await set(deleteCampaignContact$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(deleteContactParams$),
    });
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return mapMutationError(result);
    }
    return { status: 204 as const, body: undefined };
  },
);

// ---------------------------------------------------------------------------
// Emails Handlers
// ---------------------------------------------------------------------------

const listEmailsParams$ = pathParamsOf(campaignContract.listEmails);
const listEmailsQuery$ = queryOf(campaignContract.listEmails);
const listEmailsInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const result = await set(listCampaignEmails$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(listEmailsParams$),
    ...get(listEmailsQuery$),
  });
  signal.throwIfAborted();
  if (result.kind !== "ok") {
    return mapMutationError(result);
  }
  return { status: 200 as const, body: result.data };
});

const upsertEmailsParams$ = pathParamsOf(campaignContract.upsertEmails);
const upsertEmailsBody$ = bodyResultOf(campaignContract.upsertEmails);
const upsertEmailsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(upsertEmailsBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(upsertCampaignEmails$, {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(upsertEmailsParams$),
      ...bodyResult.data,
    });
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return mapMutationError(result);
    }
    return { status: 200 as const, body: result.data };
  },
);

const updateEmailParams$ = pathParamsOf(campaignContract.updateEmail);
const updateEmailBody$ = bodyResultOf(campaignContract.updateEmail);
const updateEmailInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(updateEmailBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(updateCampaignEmail$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(updateEmailParams$),
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  if (result.kind !== "ok") {
    return mapMutationError(result);
  }
  return { status: 200 as const, body: { email: result.data } };
});

// ---------------------------------------------------------------------------
// Feature Switch & Auth Policies
// ---------------------------------------------------------------------------

const peopleCampaignEnabled$ = command(async ({ get }) => {
  const auth = get(organizationAuthContext$);
  const overrides = await get(
    userFeatureSwitchOverrides(auth.orgId, auth.userId),
  );
  return isFeatureEnabled(FeatureSwitchKey.PeopleCampaign, {
    orgId: auth.orgId,
    userId: auth.userId,
    overrides,
  });
});

const campaignReadAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  requiredCapability: "campaign:read" as const,
  accept: Object.freeze(["session", "agent"] as const),
});

const campaignWriteAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  requiredCapability: "campaign:write" as const,
  accept: Object.freeze(["session", "agent"] as const),
});

const campaignHumanWriteAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  accept: Object.freeze(["session"] as const),
});

function campaignRoute<T>(
  policy:
    | typeof campaignReadAuth
    | typeof campaignWriteAuth
    | typeof campaignHumanWriteAuth,
  inner$: Command<Promise<T>, [AbortSignal]>,
) {
  return authRoute(
    policy,
    command(async ({ set }, signal: AbortSignal) => {
      const enabled = await set(peopleCampaignEnabled$);
      signal.throwIfAborted();
      if (!enabled) {
        return resourceUnavailable("People Campaign is not enabled");
      }
      return set(inner$, signal);
    }),
  );
}

export const campaignRoutes: readonly RouteEntry[] = [
  // Static paths before :campaignId
  {
    route: campaignContract.createForm,
    handler: campaignRoute(campaignWriteAuth, createFormInner$),
  },
  {
    route: campaignContract.getForm,
    handler: campaignRoute(campaignReadAuth, getFormInner$),
  },
  {
    route: campaignContract.confirmForm,
    handler: campaignRoute(campaignHumanWriteAuth, confirmFormInner$),
  },
  {
    route: campaignContract.listSenderConnectors,
    handler: campaignRoute(campaignReadAuth, listSenderConnectorsInner$),
  },
  {
    route: campaignContract.createEmailStrategy,
    handler: campaignRoute(campaignWriteAuth, createEmailStrategyInner$),
  },
  {
    route: campaignContract.getEmailStrategy,
    handler: campaignRoute(campaignReadAuth, getEmailStrategyInner$),
  },
  {
    route: campaignContract.updateEmailStrategy,
    handler: campaignRoute(campaignWriteAuth, updateEmailStrategyInner$),
  },

  // Campaigns
  {
    route: campaignContract.listCampaigns,
    handler: campaignRoute(campaignReadAuth, listCampaignsInner$),
  },
  {
    route: campaignContract.createCampaign,
    handler: campaignRoute(campaignWriteAuth, createCampaignInner$),
  },
  {
    route: campaignContract.getCampaign,
    handler: campaignRoute(campaignReadAuth, getCampaignInner$),
  },
  {
    route: campaignContract.updateCampaign,
    handler: campaignRoute(campaignWriteAuth, updateCampaignInner$),
  },
  {
    route: campaignContract.deleteCampaign,
    handler: campaignRoute(campaignHumanWriteAuth, deleteCampaignInner$),
  },
  {
    route: campaignContract.linkCampaignThread,
    handler: campaignRoute(campaignWriteAuth, linkCampaignThreadInner$),
  },

  // Contacts
  {
    route: campaignContract.addContacts,
    handler: campaignRoute(campaignWriteAuth, addContactsInner$),
  },
  {
    route: campaignContract.updateContact,
    handler: campaignRoute(campaignWriteAuth, updateContactInner$),
  },
  {
    route: campaignContract.deleteContact,
    handler: campaignRoute(campaignWriteAuth, deleteContactInner$),
  },

  // Emails
  {
    route: campaignContract.listEmails,
    handler: campaignRoute(campaignReadAuth, listEmailsInner$),
  },
  {
    route: campaignContract.upsertEmails,
    handler: campaignRoute(campaignWriteAuth, upsertEmailsInner$),
  },
  {
    route: campaignContract.updateEmail,
    handler: campaignRoute(campaignWriteAuth, updateEmailInner$),
  },
];
