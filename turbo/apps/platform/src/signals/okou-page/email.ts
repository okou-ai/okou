import { command, computed, state } from "ccstate";
import { emailConnectBodySchema } from "@okouai/api-contracts/validators/integrations-email";
import { integrationsEmailContract } from "@okouai/api-contracts/client/integrations-email";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { pageVersion$ } from "../page-signal.ts";
import { searchParams$ } from "../route.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { onRef } from "../utils.ts";

const reload$ = state(0);
const internalDialogOpen$ = state(false);
const codeRequestVersion$ = state(0);
const internalTrigger$ = state<HTMLButtonElement | null>(null);

export const emailConnectionTriggerRef$ = onRef(
  command(({ set }, element: HTMLButtonElement, signal: AbortSignal) => {
    set(internalTrigger$, element);
    signal.addEventListener(
      "abort",
      () => {
        set(internalTrigger$, null);
      },
      { once: true },
    );
  }),
);

export const emailConnectionFinalFocus$ = command(({ get }) => {
  return get(internalTrigger$);
});

export const emailConnectionCode$ = computed(async (get) => {
  if (get(codeRequestVersion$) === 0) {
    return null;
  }
  const response = await accept(
    get(apiClient$)(integrationsEmailContract).createLinkCode({
      headers: {},
    }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return response.body;
});

export const createEmailConnectionCode$ = command(({ set }) => {
  set(codeRequestVersion$, (version) => {
    return version + 1;
  });
});

export const emailConnectDialogOpen$ = computed((get) => {
  return get(internalDialogOpen$);
});

export const setEmailConnectDialogOpen$ = command(({ set }, open: boolean) => {
  if (open) {
    set(codeRequestVersion$, 0);
  }
  set(internalDialogOpen$, open);
});

export const addEmailConnection$ = command(({ set }) => {
  set(internalDialogOpen$, true);
  set(codeRequestVersion$, (version) => {
    return version + 1;
  });
});

export const emailLinkStatus$ = computed(async (get) => {
  get(reload$);
  return (
    await accept(
      get(apiClient$)(integrationsEmailContract).getLinkStatus({
        headers: {},
      }),
      [200],
      undefined,
      { showErrorToast: false },
    )
  ).body;
});

export const emailConnectParams$ = computed((get) => {
  const params = get(searchParams$);
  if (
    !params.has("message") &&
    !params.has("signature") &&
    !params.has("expires")
  ) {
    return null;
  }
  return emailConnectBodySchema.safeParse({
    messageId: params.get("message"),
    expires: Number(params.get("expires")),
    signature: params.get("signature"),
  });
});

export const emailConnection$ = computed(async (get) => {
  get(pageVersion$);
  const params = get(emailConnectParams$);
  if (!params?.success) {
    return null;
  }
  const response = await accept(
    get(apiClient$)(integrationsEmailContract).connect({
      headers: {},
      body: params.data,
    }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  toast.success(
    i18n.t(($) => {
      return $.works.email.connected;
    }),
    { description: response.body.emailAddress },
  );
  return response.body;
});

export const deleteEmailConnection$ = command(
  async ({ get, set }, emailAddress: string, signal: AbortSignal) => {
    await accept(
      get(apiClient$)(integrationsEmailContract).unlink({
        headers: {},
        body: { emailAddress },
        fetchOptions: { signal },
      }),
      [204],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    set(reloadEmailLinkStatus$);
  },
);

const reloadEmailLinkStatus$ = command(({ set }) => {
  set(reload$, (value) => {
    return value + 1;
  });
});

const refreshEmailFromChange$ = command(({ set }) => {
  set(reloadEmailLinkStatus$);
  return false;
});

export const watchEmailConnection$ = command(({ set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  set(
    setAblyLoop$,
    {
      topic: "email:changed",
      loopCommand$: refreshEmailFromChange$,
    },
    signal,
  );
  set(
    setAblyLoop$,
    {
      topic: "connector:changed",
      loopCommand$: refreshEmailFromChange$,
    },
    signal,
  );
});
