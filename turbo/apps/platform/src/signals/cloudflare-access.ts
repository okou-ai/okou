import { restoreRemoteFormDraft$ } from "./remote-form-draft.ts";
import {
  applyRemoteNetworkScope$,
  resetRemoteNetworkScope$,
} from "./remote-network-scope.ts";
import type {
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import { cloudflareAccessContract } from "@okouai/api-contracts/client/cloudflare-access";
import {
  createCloudflareAccessConfigRequestSchema,
  scopedCloudflareAccessConfigSchema,
} from "@okouai/api-contracts/validators/cloudflare-access";
import type {
  ScopedCloudflareAccessConfig,
  CloudflareAccessImpactPreview,
} from "@okouai/api-contracts/contracts/cloudflare-access";
import { CLOUDFLARE_ACCESS_ERROR_CODES } from "@okouai/api-contracts/contracts/cloudflare-access-errors";
import { command, computed, state } from "ccstate";
import { object, string } from "zod";

import { accept } from "../lib/accept.ts";
import { sortByName, sortRemoteHosts } from "../lib/remote-resource-order.ts";
import { nameCollator$ } from "./locale-formatters.ts";
import { apiClient$ } from "./api-client.ts";
import {
  authenticatedIdentity$,
  authenticatedSessionKey$,
  clerk$,
  currentOrgInfo$,
  user$,
} from "./auth.ts";
import { isOrgAdmin$ } from "./org.ts";
import { setAblyPayloadLoop$ } from "./realtime.ts";
import { invalidateRemoteAccess$ } from "./remote-access-refresh.ts";
import { onRef, resetSignal } from "./utils.ts";
import {
  openRemoteNetworkEditor$,
  closeRemoteNetworkEditor$,
} from "./remote-network-location.ts";

const cloudflareAccessChangedPayloadSchema = object({
  orgId: string().min(1),
}).strict();

export const cloudflareAccessIdentity$ = computed(async (get) => {
  const [user, identity] = await Promise.all([
    get(user$),
    get(authenticatedIdentity$),
  ]);
  return user ? `${identity.orgId}:${user.id}` : null;
});

const cloudflareAccessClient$ = computed(async (get) => {
  const [identity, clerk] = await Promise.all([
    get(cloudflareAccessIdentity$),
    get(clerk$),
  ]);
  const getSession = () => {
    const session = clerk.session;
    if (
      !identity ||
      !session ||
      identity !== `${clerk.organization?.id}:${clerk.user?.id}`
    ) {
      throw new DOMException("Cloudflare Access owner changed", "AbortError");
    }
    return session;
  };
  const getTokenGuard = () => {
    const session = getSession();
    return () => {
      if (getSession().id !== session.id) {
        throw new DOMException("Cloudflare Access owner changed", "AbortError");
      }
    };
  };
  return {
    identity,
    client: get(apiClient$)(cloudflareAccessContract, { getTokenGuard }),
  };
});

const reload$ = state(0);

export const invalidateCloudflareAccess$ = command(({ set }) => {
  set(reload$, (value) => {
    return value + 1;
  });
  set(invalidateRemoteAccess$);
});

const cloudflareAccessConfigsData$ = computed(async (get) => {
  get(reload$);
  if (!(await get(cloudflareAccessIdentity$))) {
    return null;
  }
  const result = await accept(
    (await get(cloudflareAccessClient$)).client.list({
      query: { view: "scoped", includeCustomConnectors: "true" },
    }),
    [200, 404],
    undefined,
    { showErrorToast: false },
  );
  return result.status === 200
    ? result.body.configs.map((config) => {
        return scopedCloudflareAccessConfigSchema.parse(config);
      })
    : null;
});
export const cloudflareAccessConfigs$ = computed(async (get) => {
  const collator = get(nameCollator$);
  const configs = await get(cloudflareAccessConfigsData$);
  return configs
    ? sortByName(
        configs.map((config) => {
          return {
            ...config,
            sshHosts: sortRemoteHosts(config.sshHosts, collator),
            vncHosts: sortRemoteHosts(config.vncHosts, collator),
          };
        }),
        collator,
        (config) => {
          return { name: config.name, id: config.id };
        },
      )
    : null;
});

const onCloudflareAccessChanged$ = command(
  async ({ get, set }, payload: unknown, signal: AbortSignal) => {
    const parsed = cloudflareAccessChangedPayloadSchema.safeParse(payload);
    if (!parsed.success) {
      return false;
    }
    const org = await get(currentOrgInfo$);
    signal.throwIfAborted();
    if (org?.id === parsed.data.orgId) {
      set(invalidateCloudflareAccess$);
    }
    return false;
  },
);

export const subscribeCloudflareAccessChanged$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyPayloadLoop$,
      {
        topic: "cloudflare-access:changed",
        loopCommand$: onCloudflareAccessChanged$,
      },
      signal,
    );
  },
);

export interface CloudflareAccessDialogState {
  readonly sessionKey: string | null;
  readonly identity: string;
  readonly kind: "create" | "edit" | "delete";
  readonly config: ScopedCloudflareAccessConfig | null;
  readonly scope: "personal" | "organization";
}

const dialog$ = state<CloudflareAccessDialogState | null>(null);
const createScope$ = state<"personal" | "organization">("personal");
export const cloudflareAccessCreateScope$ = computed((get) => {
  return get(createScope$);
});
const conflict$ = state<string | null>(null);
const replaceToken$ = state(false);
const saveMessage$ = state<string | null>(null);
const unresolvedSave$ = state<{
  readonly dialog: CloudflareAccessDialogState;
  readonly id: string;
} | null>(null);
const resetFormSave$ = resetSignal();

export const cloudflareAccessDialog$ = computed(async (get) => {
  const dialog = get(dialog$);
  return dialog?.identity === (await get(cloudflareAccessIdentity$))
    ? dialog
    : null;
});

export const cloudflareAccessConflict$ = computed((get) => {
  return get(conflict$);
});

export const cloudflareAccessReplaceToken$ = computed((get) => {
  return get(replaceToken$);
});

export const cloudflareAccessSaveMessage$ = computed((get) => {
  return get(saveMessage$);
});

export const cloudflareAccessSaveUncertain$ = computed((get) => {
  const attempt = get(unresolvedSave$);
  return attempt !== null && attempt.dialog === get(dialog$);
});

const abandonCloudflareAccessSave$ = command(({ set }) => {
  set(unresolvedSave$, null);
  set(saveMessage$, null);
});

export const mountCloudflareAccessForm$ = onRef(
  command(({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    form.querySelector("input")?.focus();
    set(restoreRemoteFormDraft$, form, get(dialog$));
    signal.addEventListener(
      "abort",
      () => {
        set(resetFormSave$);
        set(abandonCloudflareAccessSave$);
        form.reset();
      },
      { once: true },
    );
  }),
);

export const replaceCloudflareAccessToken$ = command(
  ({ set }, replace: boolean) => {
    set(replaceToken$, replace);
  },
);

export const chooseCloudflareAccessScope$ = command(
  async (
    { get, set },
    scope: "personal" | "organization",
    signal: AbortSignal,
  ) => {
    const dialog = await get(cloudflareAccessDialog$);
    signal.throwIfAborted();
    if (
      !dialog ||
      dialog.kind !== "create" ||
      (scope === "organization" && !(await get(isOrgAdmin$)))
    ) {
      return;
    }
    signal.throwIfAborted();
    if (get(dialog$) === dialog) {
      set(createScope$, scope);
    }
  },
);

const prepareCloudflareAccessDialog$ = command(
  async (
    { get, set },
    kind: CloudflareAccessDialogState["kind"],
    config: ScopedCloudflareAccessConfig | null,
    updateLocation: boolean,
    signal: AbortSignal,
  ) => {
    const identity = await get(cloudflareAccessIdentity$);
    signal.throwIfAborted();
    if (!identity) {
      return;
    }
    if (config?.scope === "organization" && !(await get(isOrgAdmin$))) {
      return;
    }
    signal.throwIfAborted();
    set(conflict$, null);
    set(replaceToken$, false);
    set(createScope$, "personal");
    set(dialog$, {
      identity,
      sessionKey: get(authenticatedSessionKey$),
      kind,
      config,
      scope: config?.scope ?? "personal",
    });
    if (updateLocation && (kind === "create" || kind === "edit")) {
      set(openRemoteNetworkEditor$, "cloudflare", config?.id ?? null);
    }
  },
);

export const openCloudflareAccessDialog$ = command(
  (
    { set },
    kind: CloudflareAccessDialogState["kind"],
    config: ScopedCloudflareAccessConfig | null,
    signal: AbortSignal,
  ) => {
    return set(prepareCloudflareAccessDialog$, kind, config, true, signal);
  },
);
export const startCloudflareAccessCreation$ = command(
  ({ set }, signal: AbortSignal) => {
    return set(prepareCloudflareAccessDialog$, "create", null, false, signal);
  },
);

export const closeCloudflareAccessDialog$ = command(
  ({ set }, preserveLocation = false) => {
    if (!preserveLocation) {
      set(closeRemoteNetworkEditor$, "cloudflare");
    }
    set(resetRemoteNetworkScope$);
    set(abandonCloudflareAccessSave$);
    set(conflict$, null);
    set(replaceToken$, false);
    set(dialog$, null);
  },
);

function textField(form: HTMLFormElement, name: string): string {
  const field = form.elements.namedItem(name);
  if (!(field instanceof HTMLInputElement)) {
    throw new Error(`Missing Cloudflare Access form field: ${name}`);
  }
  return field.value;
}

function credentialsFromForm(form: HTMLFormElement) {
  return {
    clientId: textField(form, "clientId"),
    clientSecret: textField(form, "clientSecret"),
  };
}

async function updateCloudflareAccessConfig(
  client: InitClientReturn<typeof cloudflareAccessContract, InitClientArgs>,
  dialog: CloudflareAccessDialogState,
  form: HTMLFormElement,
  editor: {
    readonly replace: boolean;
  },
  signal: AbortSignal,
): Promise<string | null> {
  const config = dialog.config;
  if (!config) {
    throw new Error("Cloudflare Access edit requires a configuration");
  }
  const params = { configId: config.id };
  const expectedRevision = config.revision;
  if (dialog.kind === "delete") {
    const result = await accept(
      client.delete({
        params,
        query: { view: "scoped" },
        body: { expectedRevision },
        fetchOptions: { signal },
      }),
      [204, 403, 404, 409],
      signal,
    );
    return result.status === 204 ? null : result.body.error.code;
  }
  const name = textField(form, "accessName").trim();
  if (name === config.name && !editor.replace) {
    return null;
  }
  const result = await accept(
    client.update({
      params,
      query: { view: "scoped" },
      body: {
        expectedRevision,
        name,
        ...(editor.replace ? { credentials: credentialsFromForm(form) } : {}),
      },
      fetchOptions: { signal },
    }),
    [200, 403, 404, 409],
    signal,
  );
  return result.status === 200 ? null : result.body.error.code;
}

const finishCloudflareAccessCreate$ = command(
  (
    { get, set },
    dialog: CloudflareAccessDialogState,
    result:
      | { readonly status: 201 | 204 }
      | {
          readonly status: 400 | 403 | 404 | 409 | 500;
          readonly body: { readonly error: { readonly code: string } };
        },
  ) => {
    if (get(dialog$) !== dialog) {
      return false;
    }
    if (result.status === 201 || result.status === 204) {
      set(unresolvedSave$, null);
      return true;
    }
    if (result.status === 500) {
      return false;
    }
    if (!("body" in result)) {
      return false;
    }
    set(unresolvedSave$, null);
    if (result.status === 400) {
      set(saveMessage$, result.body.error.code);
    } else {
      set(conflict$, result.body.error.code);
    }
    return false;
  },
);

export const saveCloudflareAccess$ = command(
  async ({ get, set }, form: HTMLFormElement, parentSignal: AbortSignal) => {
    if (get(cloudflareAccessSaveUncertain$)) {
      return;
    }
    const signal = set(resetFormSave$, parentSignal);
    let dialog = await get(cloudflareAccessDialog$);
    signal.throwIfAborted();
    if (!dialog) {
      return;
    }
    const clients = await get(cloudflareAccessClient$);
    signal.throwIfAborted();
    if (clients.identity !== dialog.identity) {
      return;
    }
    if (dialog.kind === "edit" && dialog.config) {
      const config = await set(
        applyRemoteNetworkScope$,
        "cloudflare",
        dialog.config,
        signal,
      );
      signal.throwIfAborted();
      if (!config) {
        return;
      }
      if (get(dialog$) !== dialog) {
        return;
      }
      if (config !== dialog.config) {
        dialog = { ...dialog, config, scope: config.scope };
        set(dialog$, dialog);
        set(invalidateCloudflareAccess$);
      }
    }
    let conflict: string | null = null;
    let savedId: string | undefined;
    if (dialog.kind === "create") {
      const scope = get(createScope$);
      const id = crypto.randomUUID();
      if (scope === "organization" && !(await get(isOrgAdmin$))) {
        set(conflict$, CLOUDFLARE_ACCESS_ERROR_CODES.FORBIDDEN);
        return;
      }
      signal.throwIfAborted();
      const body = createCloudflareAccessConfigRequestSchema.parse({
        id,
        name: textField(form, "accessName"),
        credentials: credentialsFromForm(form),
        scope,
      });
      set(saveMessage$, null);
      set(unresolvedSave$, { dialog, id });
      const result = await accept(
        clients.client.create({
          query: { view: "scoped" },
          body,
          fetchOptions: { signal },
        }),
        [201, 204, 400, 403, 404, 409, 500],
        signal,
      );
      if (!set(finishCloudflareAccessCreate$, dialog, result)) {
        return;
      }
      savedId = id;
    } else {
      if (dialog.scope === "organization" && !(await get(isOrgAdmin$))) {
        set(conflict$, CLOUDFLARE_ACCESS_ERROR_CODES.FORBIDDEN);
        return;
      }
      signal.throwIfAborted();
      conflict = await updateCloudflareAccessConfig(
        clients.client,
        dialog,
        form,
        {
          replace: get(cloudflareAccessReplaceToken$),
        },
        signal,
      );
    }
    signal.throwIfAborted();
    if (dialog.identity !== (await get(cloudflareAccessIdentity$))) {
      return;
    }
    signal.throwIfAborted();
    if (get(dialog$) !== dialog) {
      return;
    }
    if (conflict) {
      set(conflict$, conflict);
      return;
    }
    set(closeCloudflareAccessDialog$);
    set(invalidateCloudflareAccess$);
    return savedId;
  },
);

interface ReviewedAccessDialog {
  readonly identity: string;
  readonly configId: string;
  readonly name: string;
  readonly revision: number;
}
const deletionDialog$ = state<ReviewedAccessDialog | null>(null);
const deletionError$ = state<string | null>(null);
const deletionAcknowledged$ = state<string | null>(null);
export const cloudflareAccessDeletionDialog$ = computed(async (get) => {
  const dialog = get(deletionDialog$);
  return dialog?.identity === (await get(cloudflareAccessIdentity$))
    ? dialog
    : null;
});
export const cloudflareAccessDeletionError$ = computed((get) => {
  return get(deletionError$);
});
export const cloudflareAccessDeletionAcknowledged$ = computed((get) => {
  return get(deletionAcknowledged$);
});
export const acknowledgeCloudflareAccessDeletion$ = command(
  ({ set }, snapshot: string | null) => {
    return set(deletionAcknowledged$, snapshot);
  },
);
export const openCloudflareAccessDeletion$ = command(
  async (
    { get, set },
    config: ScopedCloudflareAccessConfig,
    signal: AbortSignal,
  ) => {
    const [identity, admin] = await Promise.all([
      get(cloudflareAccessIdentity$),
      get(isOrgAdmin$),
    ]);
    signal.throwIfAborted();
    if (!identity || !admin || config.scope !== "organization") {
      return;
    }
    set(deletionError$, null);
    set(deletionAcknowledged$, null);
    set(deletionDialog$, {
      identity,
      configId: config.id,
      name: config.name,
      revision: config.revision,
    });
  },
);
export const closeCloudflareAccessDeletion$ = command(({ set }) => {
  set(deletionDialog$, null);
  set(deletionError$, null);
  set(deletionAcknowledged$, null);
});
export const cloudflareAccessDeletionPreview$ = computed(async (get) => {
  get(reload$);
  const dialog = await get(cloudflareAccessDeletionDialog$);
  if (!dialog) {
    return null;
  }
  const client = await get(cloudflareAccessClient$);
  if (client.identity !== dialog.identity) {
    return null;
  }
  const result = await accept(
    client.client.impactPreview({
      params: { configId: dialog.configId },
      query: { operation: "delete" },
    }),
    [200, 403, 404],
    undefined,
    { showErrorToast: false },
  );
  return result.status === 200 ? result.body : null;
});
export const confirmCloudflareAccessDeletion$ = command(
  async (
    { get, set },
    preview: CloudflareAccessImpactPreview,
    signal: AbortSignal,
  ) => {
    const dialog = await get(cloudflareAccessDeletionDialog$);
    signal.throwIfAborted();
    if (!dialog || !(await get(isOrgAdmin$))) {
      set(deletionError$, CLOUDFLARE_ACCESS_ERROR_CODES.FORBIDDEN);
      return;
    }
    if (
      preview.ownHostCount > 0 ||
      (preview.otherHostCount > 0 &&
        get(deletionAcknowledged$) !== preview.impactSnapshot)
    ) {
      return;
    }
    const client = await get(cloudflareAccessClient$);
    signal.throwIfAborted();
    if (client.identity !== dialog.identity) {
      return;
    }
    const [outcome] = await Promise.allSettled([
      accept(
        client.client.delete({
          params: { configId: dialog.configId },
          query: { view: "scoped" },
          body: {
            expectedRevision: preview.expectedRevision,
            impactSnapshot: preview.impactSnapshot,
          },
          fetchOptions: { signal },
        }),
        [204, 403, 404, 409],
        signal,
      ),
    ]);
    signal.throwIfAborted();
    if (get(deletionDialog$) !== dialog) {
      return;
    }
    if (outcome.status === "rejected") {
      set(deletionError$, "uncertain");
    } else if (outcome.value.status === 204) {
      set(invalidateCloudflareAccess$);
      set(closeCloudflareAccessDeletion$);
    } else {
      set(deletionError$, outcome.value.body.error.code);
      set(invalidateCloudflareAccess$);
    }
  },
);
