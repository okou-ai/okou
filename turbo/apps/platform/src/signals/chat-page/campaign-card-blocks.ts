import { campaignContract } from "@okouai/api-contracts/client/campaign";
import type {
  CampaignDetail,
  CampaignEmailStrategy,
  CampaignStatus,
  ListCampaignSenderConnectorsResponse,
  PeopleForm,
  PeopleFormValue,
  PeopleFormValues,
  UpdateCampaignEmailStrategyInput,
} from "@okouai/api-contracts/contracts/campaign";
import {
  CAMPAIGN_EMAIL_STRATEGY_PATH,
  CAMPAIGN_PATH,
  PEOPLE_FORM_PATH,
  parseCampaignEmailStrategyRefParams,
  parseCampaignRefParams,
  parsePeopleFormRefParams,
} from "@okouai/core/campaign-workspace";
import { command, computed, state, type Command, type Computed } from "ccstate";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  createEmailStrategyEditorSignals,
  type EmailStrategyEditorSignals,
} from "../campaigns/email-strategy-editor-signals.ts";
import { peopleCampaignEnabled$ } from "../campaigns/people-campaign-enabled.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

// ---------------------------------------------------------------------------
// People Form Card
// ---------------------------------------------------------------------------

export interface PeopleFormCardDescriptor {
  readonly formId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export interface PeopleFormCardSignals extends PeopleFormCardDescriptor {
  readonly form$: Computed<Promise<PeopleForm | null>>;
  readonly draftOverrides$: Computed<Readonly<Record<string, PeopleFormValue>>>;
  readonly customDrafts$: Computed<Readonly<Record<string, string>>>;
  readonly validationError$: Computed<string | null>;
  readonly setFieldValue$: Command<void, [key: string, value: PeopleFormValue]>;
  readonly setCustomDraft$: Command<void, [key: string, value: string]>;
  readonly setValidationError$: Command<void, [error: string | null]>;
  readonly confirm$: Command<
    Promise<PeopleForm | null>,
    [values: PeopleFormValues, signal: AbortSignal]
  >;
  readonly reload$: Command<void, []>;
}

export type PeopleFormCardSignalsRegistry = CardSignalsRegistry<
  PeopleFormCardDescriptor,
  PeopleFormCardSignals
>;

export function parsePeopleFormUrl({
  url,
  value,
}: TrustedPlatformLink): PeopleFormCardDescriptor | null {
  if (url.pathname !== PEOPLE_FORM_PATH) {
    return null;
  }
  const formId = parsePeopleFormRefParams(url.searchParams, url.hash);
  if (!formId) {
    return null;
  }
  return {
    formId,
    originalUrl: value,
    href: `${PEOPLE_FORM_PATH}?form=${formId}`,
  };
}

function createPeopleFormCardSignals(
  descriptor: PeopleFormCardDescriptor,
): PeopleFormCardSignals {
  const override$ = state<PeopleForm | null | undefined>(undefined);
  const reloadVersion$ = state(0);
  const draftOverrides$ = state<Readonly<Record<string, PeopleFormValue>>>({});
  const customDrafts$ = state<Readonly<Record<string, string>>>({});
  const validationError$ = state<string | null>(null);

  const form$ = computed(async (get): Promise<PeopleForm | null> => {
    get(reloadVersion$);
    const enabled = await get(peopleCampaignEnabled$);
    if (!enabled) {
      return null;
    }
    const override = get(override$);
    if (override !== undefined) {
      return override;
    }
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.getForm({
        params: { formId: descriptor.formId },
      }),
      [200, 403, 404],
      undefined,
      { showErrorToast: false },
    );
    return response.status === 200 ? response.body.form : null;
  });

  const reload$ = command(({ set }) => {
    set(override$, undefined);
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });

  const setFieldValue$ = command(
    ({ get, set }, key: string, value: PeopleFormValue) => {
      set(validationError$, null);
      set(draftOverrides$, { ...get(draftOverrides$), [key]: value });
    },
  );

  const setCustomDraft$ = command(
    ({ get, set }, key: string, value: string) => {
      set(customDrafts$, { ...get(customDrafts$), [key]: value });
    },
  );

  const setValidationError$ = command(({ set }, error: string | null) => {
    set(validationError$, error);
  });

  const confirm$ = command(
    async (
      { get, set },
      values: PeopleFormValues,
      signal: AbortSignal,
    ): Promise<PeopleForm | null> => {
      signal.throwIfAborted();
      const client = get(apiClient$)(campaignContract);
      const response = await accept(
        client.confirmForm({
          params: { formId: descriptor.formId },
          body: { values },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(override$, response.body.form);
      return response.body.form;
    },
  );

  return {
    ...descriptor,
    form$,
    draftOverrides$: computed((get) => {
      return get(draftOverrides$);
    }),
    customDrafts$: computed((get) => {
      return get(customDrafts$);
    }),
    validationError$: computed((get) => {
      return get(validationError$);
    }),
    setFieldValue$,
    setCustomDraft$,
    setValidationError$,
    confirm$,
    reload$,
  };
}

export function createPeopleFormCardSignalsRegistry(): PeopleFormCardSignalsRegistry {
  return createCardSignalsRegistry((descriptor) => {
    return descriptor.formId;
  }, createPeopleFormCardSignals);
}

// ---------------------------------------------------------------------------
// Campaign Shortlist Card
// ---------------------------------------------------------------------------

export interface CampaignShortlistCardDescriptor {
  readonly campaignId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export interface CampaignShortlistCardSignals extends CampaignShortlistCardDescriptor {
  readonly campaign$: Computed<Promise<CampaignDetail | null>>;
  readonly updateStatus$: Command<
    Promise<CampaignDetail | null>,
    [status: CampaignStatus, signal: AbortSignal]
  >;
  readonly reload$: Command<void, []>;
}

export type CampaignShortlistCardSignalsRegistry = CardSignalsRegistry<
  CampaignShortlistCardDescriptor,
  CampaignShortlistCardSignals
>;

export function parseCampaignShortlistUrl({
  url,
  value,
}: TrustedPlatformLink): CampaignShortlistCardDescriptor | null {
  if (url.pathname !== CAMPAIGN_PATH) {
    return null;
  }
  const campaignId = parseCampaignRefParams(url.searchParams, url.hash);
  if (!campaignId) {
    return null;
  }
  return {
    campaignId,
    originalUrl: value,
    href: `${CAMPAIGN_PATH}?campaign=${campaignId}`,
  };
}

function createCampaignShortlistCardSignals(
  descriptor: CampaignShortlistCardDescriptor,
): CampaignShortlistCardSignals {
  const override$ = state<CampaignDetail | null | undefined>(undefined);
  const reloadVersion$ = state(0);

  const campaign$ = computed(async (get): Promise<CampaignDetail | null> => {
    get(reloadVersion$);
    const enabled = await get(peopleCampaignEnabled$);
    if (!enabled) {
      return null;
    }
    const override = get(override$);
    if (override !== undefined) {
      return override;
    }
    const client = get(apiClient$)(campaignContract);
    const response = await accept(
      client.getCampaign({
        params: { campaignId: descriptor.campaignId },
      }),
      [200, 403, 404],
      undefined,
      { showErrorToast: false },
    );
    return response.status === 200 ? response.body.campaign : null;
  });

  const reload$ = command(({ set }) => {
    set(override$, undefined);
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });

  const updateStatus$ = command(
    async (
      { get, set },
      status: CampaignStatus,
      signal: AbortSignal,
    ): Promise<CampaignDetail | null> => {
      signal.throwIfAborted();
      const client = get(apiClient$)(campaignContract);
      const response = await accept(
        client.updateCampaign({
          params: { campaignId: descriptor.campaignId },
          body: { status },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(override$, response.body.campaign);
      return response.body.campaign;
    },
  );

  return {
    ...descriptor,
    campaign$,
    updateStatus$,
    reload$,
  };
}

export function createCampaignShortlistCardSignalsRegistry(): CampaignShortlistCardSignalsRegistry {
  return createCardSignalsRegistry((descriptor) => {
    return descriptor.campaignId;
  }, createCampaignShortlistCardSignals);
}

// ---------------------------------------------------------------------------
// Campaign Email Strategy Card
// ---------------------------------------------------------------------------

export interface CampaignEmailStrategyCardDescriptor {
  readonly strategyId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export interface CampaignEmailStrategyCardSignals extends CampaignEmailStrategyCardDescriptor {
  readonly strategy$: Computed<Promise<CampaignEmailStrategy | null>>;
  readonly senderConnectors$: Computed<
    Promise<ListCampaignSenderConnectorsResponse>
  >;
  readonly editor: EmailStrategyEditorSignals;
  readonly updateStrategy$: Command<
    Promise<CampaignEmailStrategy | null>,
    [input: UpdateCampaignEmailStrategyInput, signal: AbortSignal]
  >;
  readonly reload$: Command<void, []>;
}

export type CampaignEmailStrategyCardSignalsRegistry = CardSignalsRegistry<
  CampaignEmailStrategyCardDescriptor,
  CampaignEmailStrategyCardSignals
>;

export function parseCampaignEmailStrategyUrl({
  url,
  value,
}: TrustedPlatformLink): CampaignEmailStrategyCardDescriptor | null {
  if (url.pathname !== CAMPAIGN_EMAIL_STRATEGY_PATH) {
    return null;
  }
  const strategyId = parseCampaignEmailStrategyRefParams(
    url.searchParams,
    url.hash,
  );
  if (!strategyId) {
    return null;
  }
  return {
    strategyId,
    originalUrl: value,
    href: `${CAMPAIGN_EMAIL_STRATEGY_PATH}?strategy=${strategyId}`,
  };
}

function createCampaignEmailStrategyCardSignals(
  descriptor: CampaignEmailStrategyCardDescriptor,
): CampaignEmailStrategyCardSignals {
  const override$ = state<CampaignEmailStrategy | null | undefined>(undefined);
  const reloadVersion$ = state(0);
  const editor = createEmailStrategyEditorSignals();

  const strategy$ = computed(
    async (get): Promise<CampaignEmailStrategy | null> => {
      get(reloadVersion$);
      const enabled = await get(peopleCampaignEnabled$);
      if (!enabled) {
        return null;
      }
      const override = get(override$);
      if (override !== undefined) {
        return override;
      }
      const client = get(apiClient$)(campaignContract);
      const response = await accept(
        client.getEmailStrategy({
          params: { strategyId: descriptor.strategyId },
        }),
        [200, 403, 404],
        undefined,
        { showErrorToast: false },
      );
      return response.status === 200 ? response.body.emailStrategy : null;
    },
  );

  const senderConnectors$ = computed(
    async (get): Promise<ListCampaignSenderConnectorsResponse> => {
      get(reloadVersion$);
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

  const reload$ = command(({ set }) => {
    set(override$, undefined);
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });

  const updateStrategy$ = command(
    async (
      { get, set },
      input: UpdateCampaignEmailStrategyInput,
      signal: AbortSignal,
    ): Promise<CampaignEmailStrategy | null> => {
      signal.throwIfAborted();
      const client = get(apiClient$)(campaignContract);
      const response = await accept(
        client.updateEmailStrategy({
          params: { strategyId: descriptor.strategyId },
          body: input,
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(override$, response.body.emailStrategy);
      return response.body.emailStrategy;
    },
  );

  return {
    ...descriptor,
    strategy$,
    senderConnectors$,
    editor,
    updateStrategy$,
    reload$,
  };
}

export function createCampaignEmailStrategyCardSignalsRegistry(): CampaignEmailStrategyCardSignalsRegistry {
  return createCardSignalsRegistry((descriptor) => {
    return descriptor.strategyId;
  }, createCampaignEmailStrategyCardSignals);
}
