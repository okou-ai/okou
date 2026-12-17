import { campaignContract } from "@okouai/api-contracts/client/campaign";
import type {
  CampaignDetail,
  CampaignEmailTab,
  CampaignStatus,
  CampaignSummary,
  CreateCampaignContactItem,
  CreateCampaignEmailStrategyInput,
  CreateCampaignInput,
  ListCampaignSenderConnectorsResponse,
  UpdateCampaignContactInput,
  UpdateCampaignEmailInput,
  UpdateCampaignEmailStrategyInput,
  UpdateCampaignInput,
} from "@okouai/api-contracts/contracts/campaign";
import { command, computed, state } from "ccstate";
import { uuid } from "zod";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { replaceSearchParams$, searchParams$ } from "../route.ts";
import { peopleCampaignEnabled$ } from "./people-campaign-enabled.ts";

export type CampaignStatusFilter = "all" | CampaignStatus;
export type CampaignDetailTab = "contacts" | "emails" | "strategy";

const VALID_DETAIL_TABS: readonly CampaignDetailTab[] = [
  "contacts",
  "emails",
  "strategy",
];

function parseDetailTab(raw: string | null): CampaignDetailTab {
  if (raw && (VALID_DETAIL_TABS as readonly string[]).includes(raw)) {
    return raw as CampaignDetailTab;
  }
  return "contacts";
}

function parseCampaignId(raw: string | null): string | null {
  if (!raw) {
    return null;
  }
  const parsed = uuid().safeParse(raw);
  return parsed.success ? parsed.data.toLowerCase() : null;
}

const internalStatusFilter$ = state<CampaignStatusFilter>("all");
const internalSelectedCampaignId$ = state<string | null>(null);
const internalDetailTab$ = state<CampaignDetailTab>("contacts");
const internalEmailTab$ = state<CampaignEmailTab>("all");
const internalShowSkippedEmails$ = state(false);
const internalListVersion$ = state(0);
const internalDetailVersion$ = state(0);

export const campaignStatusFilter$ = computed((get) => {
  return get(internalStatusFilter$);
});

export const selectedCampaignTab$ = computed((get) => {
  return get(internalDetailTab$);
});

export const selectedEmailTab$ = computed((get) => {
  return get(internalEmailTab$);
});

export const showSkippedEmails$ = computed((get) => {
  return get(internalShowSkippedEmails$);
});

const syncCampaignRouteParams$ = command(
  ({ get, set }, campaignId: string | null, tab: CampaignDetailTab) => {
    const next = new URLSearchParams(get(searchParams$));
    if (campaignId) {
      next.set("campaign", campaignId);
      next.set("tab", tab);
    } else {
      next.delete("campaign");
      next.delete("tab");
    }
    set(replaceSearchParams$, next);
  },
);

export const initializeCampaignsRoute$ = command(
  ({ set }, params: URLSearchParams) => {
    const campaignId = parseCampaignId(params.get("campaign"));
    const tab = parseDetailTab(params.get("tab"));
    set(internalSelectedCampaignId$, campaignId);
    set(internalDetailTab$, tab);
    set(internalEmailTab$, "all");
    set(internalShowSkippedEmails$, false);
  },
);

export const setCampaignStatusFilter$ = command(
  ({ set }, filter: CampaignStatusFilter) => {
    set(internalStatusFilter$, filter);
  },
);

export const selectCampaign$ = command(
  ({ get, set }, campaignId: string | null) => {
    set(internalSelectedCampaignId$, campaignId);
    set(internalEmailTab$, "all");
    set(internalShowSkippedEmails$, false);
    set(syncCampaignRouteParams$, campaignId, get(internalDetailTab$));
  },
);

export const setCampaignDetailTab$ = command(
  ({ get, set }, tab: CampaignDetailTab) => {
    set(internalDetailTab$, tab);
    set(syncCampaignRouteParams$, get(internalSelectedCampaignId$), tab);
  },
);

export const setCampaignEmailTab$ = command(
  ({ set }, tab: CampaignEmailTab) => {
    set(internalEmailTab$, tab);
    set(internalShowSkippedEmails$, false);
  },
);

export const setShowSkippedEmails$ = command(({ set }, show: boolean) => {
  set(internalShowSkippedEmails$, show);
});

export const reloadCampaigns$ = command(({ set }) => {
  set(internalListVersion$, (v) => {
    return v + 1;
  });
  set(internalDetailVersion$, (v) => {
    return v + 1;
  });
});

export const campaignsList$ = computed(
  async (get): Promise<readonly CampaignSummary[]> => {
    get(internalListVersion$);
    const enabled = await get(peopleCampaignEnabled$);
    if (!enabled) {
      return [];
    }
    const statusFilter = get(internalStatusFilter$);
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.listCampaigns({
        query:
          statusFilter === "all"
            ? { limit: 100 }
            : { status: statusFilter, limit: 100 },
      }),
      [200, 403],
    );
    return response.status === 200 ? response.body.campaigns : [];
  },
);

export const effectiveSelectedCampaignId$ = computed(
  async (get): Promise<string | null> => {
    const explicit = get(internalSelectedCampaignId$);
    if (explicit) {
      return explicit;
    }
    const campaigns = await get(campaignsList$);
    return campaigns[0]?.id ?? null;
  },
);

export const selectedCampaignDetail$ = computed(
  async (get): Promise<CampaignDetail | null> => {
    get(internalDetailVersion$);
    const enabled = await get(peopleCampaignEnabled$);
    if (!enabled) {
      return null;
    }
    const campaignId = await get(effectiveSelectedCampaignId$);
    if (!campaignId) {
      return null;
    }
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.getCampaign({
        params: { campaignId },
      }),
      [200, 403, 404],
    );
    return response.status === 200 ? response.body.campaign : null;
  },
);

export const campaignSenderConnectors$ = computed(
  async (get): Promise<ListCampaignSenderConnectorsResponse> => {
    get(internalListVersion$);
    const enabled = await get(peopleCampaignEnabled$);
    if (!enabled) {
      return { connectors: [], defaultConnectorId: null };
    }
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.listSenderConnectors({}),
      [200, 403],
      undefined,
      { showErrorToast: false },
    );
    return response.status === 200
      ? response.body
      : { connectors: [], defaultConnectorId: null };
  },
);

export const createCampaign$ = command(
  async (
    { get, set },
    input: CreateCampaignInput,
    signal: AbortSignal,
  ): Promise<CampaignDetail> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.createCampaign({
        body: input,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const created = response.body.campaign;
    set(internalSelectedCampaignId$, created.id);
    set(syncCampaignRouteParams$, created.id, get(internalDetailTab$));
    set(reloadCampaigns$);
    return created;
  },
);

export const updateCampaign$ = command(
  async (
    { get, set },
    campaignId: string,
    input: UpdateCampaignInput,
    signal: AbortSignal,
  ): Promise<CampaignDetail> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.updateCampaign({
        params: { campaignId },
        body: input,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(reloadCampaigns$);
    return response.body.campaign;
  },
);

export const deleteCampaign$ = command(
  async (
    { get, set },
    campaignId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    await accept(
      client.deleteCampaign({
        params: { campaignId },
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    if (get(internalSelectedCampaignId$) === campaignId) {
      set(internalSelectedCampaignId$, null);
      set(syncCampaignRouteParams$, null, get(internalDetailTab$));
    }
    set(reloadCampaigns$);
  },
);

export const addCampaignContact$ = command(
  async (
    { get, set },
    campaignId: string,
    contact: CreateCampaignContactItem,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    await accept(
      client.addContacts({
        params: { campaignId },
        body: { contacts: [contact], onEmailConflict: "update" },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(reloadCampaigns$);
  },
);

export const updateCampaignContact$ = command(
  async (
    { get, set },
    campaignId: string,
    contactId: string,
    input: UpdateCampaignContactInput,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    await accept(
      client.updateContact({
        params: { campaignId, contactId },
        body: input,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(reloadCampaigns$);
  },
);

export const deleteCampaignContact$ = command(
  async (
    { get, set },
    campaignId: string,
    contactId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    await accept(
      client.deleteContact({
        params: { campaignId, contactId },
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    set(reloadCampaigns$);
  },
);

export const updateCampaignEmail$ = command(
  async (
    { get, set },
    campaignId: string,
    emailId: string,
    input: UpdateCampaignEmailInput,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    await accept(
      client.updateEmail({
        params: { campaignId, emailId },
        body: input,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(reloadCampaigns$);
  },
);

export const saveCampaignEmailStrategy$ = command(
  async (
    { get, set },
    campaignId: string,
    existingStrategyId: string | null,
    input: UpdateCampaignEmailStrategyInput &
      Pick<CreateCampaignEmailStrategyInput, "strategy" | "templates">,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(apiClient$)(campaignContract);
    if (existingStrategyId) {
      await accept(
        client.updateEmailStrategy({
          params: { strategyId: existingStrategyId },
          body: input,
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
    } else {
      await accept(
        client.createEmailStrategy({
          body: {
            campaignId,
            strategy: input.strategy,
            followUpDays: input.followUpDays,
            senderConnectorId: input.senderConnectorId,
            templates: input.templates,
          },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
    }
    signal.throwIfAborted();
    set(reloadCampaigns$);
  },
);
