import type {
  CampaignContactStatus,
  CampaignEmail,
} from "@okouai/api-contracts/contracts/campaign";
import { command, computed, state } from "ccstate";

import { createEmailStrategyEditorSignals } from "./email-strategy-editor-signals.ts";

export interface KeyValueDraftRow {
  readonly id: number;
  readonly label: string;
  readonly value: string;
}

export interface CreateCampaignDialogState {
  readonly open: boolean;
  readonly title: string;
  readonly status: "sourcing" | "draft";
  readonly personaRows: readonly KeyValueDraftRow[];
  readonly nextRowId: number;
}

export interface AddContactDialogState {
  readonly open: boolean;
  readonly name: string;
  readonly email: string;
  readonly status: CampaignContactStatus;
  readonly profileRows: readonly KeyValueDraftRow[];
  readonly nextRowId: number;
}

export interface EditEmailDialogState {
  readonly email: CampaignEmail | null;
  readonly subject: string;
  readonly body: string;
  readonly delayDays: string;
}

function createInitialCreateCampaignDialog(): CreateCampaignDialogState {
  return {
    open: false,
    title: "",
    status: "sourcing",
    personaRows: [{ id: 1, label: "", value: "" }],
    nextRowId: 2,
  };
}

function createInitialAddContactDialog(): AddContactDialogState {
  return {
    open: false,
    name: "",
    email: "",
    status: "ready",
    profileRows: [{ id: 1, label: "", value: "" }],
    nextRowId: 2,
  };
}

function createInitialEditEmailDialog(): EditEmailDialogState {
  return {
    email: null,
    subject: "",
    body: "",
    delayDays: "0",
  };
}

const internalCreateDialog$ = state<CreateCampaignDialogState>(
  createInitialCreateCampaignDialog(),
);
const internalDeleteConfirmOpen$ = state(false);
const internalContactsSearch$ = state("");
const internalAddContactDialog$ = state<AddContactDialogState>(
  createInitialAddContactDialog(),
);
const internalEditEmailDialog$ = state<EditEmailDialogState>(
  createInitialEditEmailDialog(),
);

export const createCampaignDialog$ = computed((get) => {
  return get(internalCreateDialog$);
});

export const deleteCampaignConfirmOpen$ = computed((get) => {
  return get(internalDeleteConfirmOpen$);
});

export const contactsSearch$ = computed((get) => {
  return get(internalContactsSearch$);
});

export const addContactDialog$ = computed((get) => {
  return get(internalAddContactDialog$);
});

export const editEmailDialog$ = computed((get) => {
  return get(internalEditEmailDialog$);
});

export const campaignPageStrategyEditor = createEmailStrategyEditorSignals();

// Create Campaign Dialog commands
export const setCreateCampaignDialogOpen$ = command(
  ({ get, set }, open: boolean) => {
    set(
      internalCreateDialog$,
      open
        ? { ...get(internalCreateDialog$), open: true }
        : createInitialCreateCampaignDialog(),
    );
  },
);

export const updateCreateCampaignDialog$ = command(
  ({ get, set }, patch: Partial<Omit<CreateCampaignDialogState, "open">>) => {
    set(internalCreateDialog$, { ...get(internalCreateDialog$), ...patch });
  },
);

export const addCreateCampaignPersonaRow$ = command(({ get, set }) => {
  const current = get(internalCreateDialog$);
  set(internalCreateDialog$, {
    ...current,
    personaRows: [
      ...current.personaRows,
      { id: current.nextRowId, label: "", value: "" },
    ],
    nextRowId: current.nextRowId + 1,
  });
});

export const updateCreateCampaignPersonaRow$ = command(
  ({ get, set }, id: number, patch: Partial<Omit<KeyValueDraftRow, "id">>) => {
    const current = get(internalCreateDialog$);
    set(internalCreateDialog$, {
      ...current,
      personaRows: current.personaRows.map((row) => {
        return row.id === id ? { ...row, ...patch } : row;
      }),
    });
  },
);

export const removeCreateCampaignPersonaRow$ = command(
  ({ get, set }, id: number) => {
    const current = get(internalCreateDialog$);
    set(internalCreateDialog$, {
      ...current,
      personaRows: current.personaRows.filter((row) => {
        return row.id !== id;
      }),
    });
  },
);

// Delete Campaign Dialog command
export const setDeleteCampaignConfirmOpen$ = command(
  ({ set }, open: boolean) => {
    set(internalDeleteConfirmOpen$, open);
  },
);

// Contacts Search & Add Contact Dialog commands
export const setContactsSearch$ = command(({ set }, value: string) => {
  set(internalContactsSearch$, value);
});

export const setAddContactDialogOpen$ = command(
  ({ get, set }, open: boolean) => {
    set(
      internalAddContactDialog$,
      open
        ? { ...get(internalAddContactDialog$), open: true }
        : createInitialAddContactDialog(),
    );
  },
);

export const updateAddContactDialog$ = command(
  ({ get, set }, patch: Partial<Omit<AddContactDialogState, "open">>) => {
    set(internalAddContactDialog$, {
      ...get(internalAddContactDialog$),
      ...patch,
    });
  },
);

export const addContactProfileRow$ = command(({ get, set }) => {
  const current = get(internalAddContactDialog$);
  set(internalAddContactDialog$, {
    ...current,
    profileRows: [
      ...current.profileRows,
      { id: current.nextRowId, label: "", value: "" },
    ],
    nextRowId: current.nextRowId + 1,
  });
});

export const updateContactProfileRow$ = command(
  ({ get, set }, id: number, patch: Partial<Omit<KeyValueDraftRow, "id">>) => {
    const current = get(internalAddContactDialog$);
    set(internalAddContactDialog$, {
      ...current,
      profileRows: current.profileRows.map((row) => {
        return row.id === id ? { ...row, ...patch } : row;
      }),
    });
  },
);

export const removeContactProfileRow$ = command(({ get, set }, id: number) => {
  const current = get(internalAddContactDialog$);
  set(internalAddContactDialog$, {
    ...current,
    profileRows: current.profileRows.filter((row) => {
      return row.id !== id;
    }),
  });
});

// Edit Email Dialog commands
export const openEditEmailDialog$ = command(({ set }, email: CampaignEmail) => {
  set(internalEditEmailDialog$, {
    email,
    subject: email.subject ?? email.mailDraft?.subject ?? "",
    body: email.body ?? "",
    delayDays: String(email.delayDays),
  });
});

export const closeEditEmailDialog$ = command(({ set }) => {
  set(internalEditEmailDialog$, createInitialEditEmailDialog());
});

export const updateEditEmailDialog$ = command(
  (
    { get, set },
    patch: Partial<
      Pick<EditEmailDialogState, "subject" | "body" | "delayDays">
    >,
  ) => {
    set(internalEditEmailDialog$, {
      ...get(internalEditEmailDialog$),
      ...patch,
    });
  },
);
