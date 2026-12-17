import type {
  CampaignEmailStrategy,
  CampaignEmailTemplate,
  UpdateCampaignEmailStrategyInput,
} from "@okouai/api-contracts/contracts/campaign";
import { command, computed, state, type Command, type Computed } from "ccstate";

export interface EmailStrategyDraft {
  readonly strategy: string;
  readonly followUpDays: readonly number[];
  readonly senderConnectorId: string | null;
  readonly templates: readonly CampaignEmailTemplate[];
}

export interface EmailStrategyEditorState {
  readonly syncKey: string;
  readonly selectedKey: string;
  readonly templates: readonly CampaignEmailTemplate[];
  readonly senderConnectorId: string | null;
  readonly followUpDays: readonly number[];
  readonly newDayInput: string;
  readonly savedNotice: boolean;
}

export interface EmailStrategyEditorSignals {
  readonly state$: Computed<EmailStrategyEditorState | null>;
  readonly initIfNeeded$: Command<
    void,
    [
      syncKey: string,
      initial: EmailStrategyDraft,
      defaultConnectorId: string | null,
    ]
  >;
  readonly selectTemplate$: Command<void, [key: string]>;
  readonly updateActiveTemplate$: Command<
    void,
    [patch: Partial<Pick<CampaignEmailTemplate, "subject" | "body">>]
  >;
  readonly setSenderConnectorId$: Command<void, [connectorId: string | null]>;
  readonly setNewDayInput$: Command<void, [value: string]>;
  readonly addFollowUpDay$: Command<void, []>;
  readonly removeFollowUpDay$: Command<void, [day: number]>;
  readonly markSaved$: Command<void, [saved: boolean]>;
  readonly buildSaveInput$: Command<
    | (UpdateCampaignEmailStrategyInput & {
        readonly strategy: string;
        readonly templates: CampaignEmailTemplate[];
      })
    | null,
    [initial: EmailStrategyDraft, defaultConnectorId: string | null]
  >;
}

export function strategyToDraft(
  strategy: CampaignEmailStrategy,
  defaultConnectorId: string | null,
): EmailStrategyDraft {
  return {
    strategy: strategy.strategy,
    followUpDays: strategy.followUpDays,
    senderConnectorId: strategy.senderConnectorId ?? defaultConnectorId,
    templates: strategy.templates,
  };
}

export function buildEditorStateFromDraft(
  syncKey: string,
  initial: EmailStrategyDraft,
  defaultConnectorId: string | null,
): EmailStrategyEditorState {
  const exists = initial.templates.some((tpl) => {
    return tpl.key === initial.strategy;
  });
  return {
    syncKey,
    selectedKey: exists ? initial.strategy : (initial.templates[0]?.key ?? ""),
    templates: initial.templates.map((tpl) => {
      return { ...tpl };
    }),
    senderConnectorId: initial.senderConnectorId ?? defaultConnectorId,
    followUpDays: [...initial.followUpDays],
    newDayInput: "",
    savedNotice: false,
  };
}

function applyTemplatePatch(
  current: EmailStrategyEditorState,
  patch: Partial<Pick<CampaignEmailTemplate, "subject" | "body">>,
): EmailStrategyEditorState {
  const active =
    current.templates.find((tpl) => {
      return tpl.key === current.selectedKey;
    }) ?? current.templates[0];
  if (!active) {
    return current;
  }
  return {
    ...current,
    savedNotice: false,
    templates: current.templates.map((tpl) => {
      return tpl.key === active.key ? { ...tpl, ...patch } : tpl;
    }),
  };
}

function applyAddFollowUpDay(
  current: EmailStrategyEditorState,
): EmailStrategyEditorState {
  const parsed = Number.parseInt(current.newDayInput.trim(), 10);
  if (!Number.isFinite(parsed) || parsed < 1 || parsed > 365) {
    return current;
  }
  if (
    current.followUpDays.length >= 10 ||
    current.followUpDays.includes(parsed)
  ) {
    return { ...current, newDayInput: "" };
  }
  return {
    ...current,
    followUpDays: [...current.followUpDays, parsed].sort((a, b) => {
      return a - b;
    }),
    newDayInput: "",
    savedNotice: false,
  };
}

function buildSavePayload(current: EmailStrategyEditorState):
  | (UpdateCampaignEmailStrategyInput & {
      readonly strategy: string;
      readonly templates: CampaignEmailTemplate[];
    })
  | null {
  const active =
    current.templates.find((tpl) => {
      return tpl.key === current.selectedKey;
    }) ?? current.templates[0];
  if (!active || current.templates.length === 0) {
    return null;
  }
  return {
    strategy: active.key,
    followUpDays: [...current.followUpDays],
    senderConnectorId: current.senderConnectorId,
    templates: current.templates.map((tpl) => {
      return { ...tpl };
    }),
  };
}

export function createEmailStrategyEditorSignals(): EmailStrategyEditorSignals {
  const internal$ = state<EmailStrategyEditorState | null>(null);

  const patchState = (
    current: EmailStrategyEditorState | null,
    updater: (s: EmailStrategyEditorState) => EmailStrategyEditorState,
  ): EmailStrategyEditorState | null => {
    return current ? updater(current) : null;
  };

  const initIfNeeded$ = command(
    (
      { get, set },
      syncKey: string,
      initial: EmailStrategyDraft,
      defaultConnectorId: string | null,
    ) => {
      if (get(internal$)?.syncKey !== syncKey) {
        set(
          internal$,
          buildEditorStateFromDraft(syncKey, initial, defaultConnectorId),
        );
      }
    },
  );

  const selectTemplate$ = command(({ get, set }, key: string) => {
    set(
      internal$,
      patchState(get(internal$), (s) => {
        return { ...s, selectedKey: key, savedNotice: false };
      }),
    );
  });

  const updateActiveTemplate$ = command(
    (
      { get, set },
      patch: Partial<Pick<CampaignEmailTemplate, "subject" | "body">>,
    ) => {
      set(
        internal$,
        patchState(get(internal$), (s) => {
          return applyTemplatePatch(s, patch);
        }),
      );
    },
  );

  const setSenderConnectorId$ = command(
    ({ get, set }, connectorId: string | null) => {
      set(
        internal$,
        patchState(get(internal$), (s) => {
          return { ...s, senderConnectorId: connectorId, savedNotice: false };
        }),
      );
    },
  );

  const setNewDayInput$ = command(({ get, set }, value: string) => {
    set(
      internal$,
      patchState(get(internal$), (s) => {
        return { ...s, newDayInput: value };
      }),
    );
  });

  const addFollowUpDay$ = command(({ get, set }) => {
    set(internal$, patchState(get(internal$), applyAddFollowUpDay));
  });

  const removeFollowUpDay$ = command(({ get, set }, day: number) => {
    set(
      internal$,
      patchState(get(internal$), (s) => {
        return {
          ...s,
          followUpDays: s.followUpDays.filter((item) => {
            return item !== day;
          }),
          savedNotice: false,
        };
      }),
    );
  });

  const markSaved$ = command(({ get, set }, saved: boolean) => {
    set(
      internal$,
      patchState(get(internal$), (s) => {
        return { ...s, savedNotice: saved };
      }),
    );
  });

  const buildSaveInput$ = command(
    (
      { get },
      initial: EmailStrategyDraft,
      defaultConnectorId: string | null,
    ) => {
      const current =
        get(internal$) ??
        buildEditorStateFromDraft("", initial, defaultConnectorId);
      return buildSavePayload(current);
    },
  );

  return {
    state$: computed((get) => {
      return get(internal$);
    }),
    initIfNeeded$,
    selectTemplate$,
    updateActiveTemplate$,
    setSenderConnectorId$,
    setNewDayInput$,
    addFollowUpDay$,
    removeFollowUpDay$,
    markSaved$,
    buildSaveInput$,
  };
}
