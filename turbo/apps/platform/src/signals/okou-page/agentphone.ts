import { command, computed, state } from "ccstate";
import { toast } from "@okouai/ui/components/ui/sonner";
import { integrationsAgentPhoneContract } from "@okouai/api-contracts/client/integrations-agentphone";
import type {
  AgentPhoneLinkCodeResponse,
  AgentPhoneLinkStatusResponse,
} from "@okouai/api-contracts/contracts/integrations-agentphone";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { i18n } from "../../i18n/index.ts";

const internalReload$ = state(0);
const internalConnectDialogOpen$ = state(false);

export const agentPhoneConnectDialogOpen$ = computed((get) => {
  return get(internalConnectDialogOpen$);
});

export const setAgentPhoneConnectDialogOpen$ = command(
  ({ set }, value: boolean) => {
    set(internalConnectDialogOpen$, value);
  },
);

export const agentPhoneLinkStatus$ = computed(
  async (get): Promise<AgentPhoneLinkStatusResponse> => {
    get(internalReload$);
    const client = get(apiClient$)(integrationsAgentPhoneContract, {
      apiBase: "api",
    });
    const result = await accept(client.getLinkStatus({ headers: {} }), [200]);
    return result.body;
  },
);

export const createAgentPhoneLinkCode$ = command(
  async ({ get }, signal: AbortSignal): Promise<AgentPhoneLinkCodeResponse> => {
    const client = get(apiClient$)(integrationsAgentPhoneContract, {
      apiBase: "api",
    });
    const result = await accept(
      client.createLinkCode({
        headers: {},
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return result.body;
  },
);

export const openAgentPhoneConnection$ = command(
  async ({ set }, signal: AbortSignal): Promise<AgentPhoneLinkCodeResponse> => {
    set(setAgentPhoneConnectDialogOpen$, true);
    return await set(createAgentPhoneLinkCode$, signal);
  },
);

export const reloadAgentPhoneLinkStatus$ = command(({ set }) => {
  set(internalReload$, (prev) => {
    return prev + 1;
  });
});

const onAgentPhoneChanged$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
    set(reloadAgentPhoneLinkStatus$);
    if (!get(internalConnectDialogOpen$)) {
      return false;
    }
    const data = await get(agentPhoneLinkStatus$);
    signal.throwIfAborted();
    if (data.linked) {
      toast.success(
        i18n.t(($) => {
          return $.connectors.providerSettings.toasts.agentphoneConnected;
        }),
      );
      set(internalConnectDialogOpen$, false);
    }
    return false;
  },
);

export const subscribeAgentPhoneChanged$ = command(
  ({ set }, signal: AbortSignal): void => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "agentphone:changed",
        loopCommand$: onAgentPhoneChanged$,
      },
      signal,
    );
  },
);

export const disconnectAgentPhone$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const client = get(apiClient$)(integrationsAgentPhoneContract, {
      apiBase: "api",
    });
    await accept(
      client.unlink({
        headers: {},
        fetchOptions: { signal },
      }),
      [204],
    );
    signal.throwIfAborted();
    set(reloadAgentPhoneLinkStatus$);
    toast.success(
      i18n.t(($) => {
        return $.connectors.providerSettings.toasts.agentphoneDisconnected;
      }),
    );
  },
);
