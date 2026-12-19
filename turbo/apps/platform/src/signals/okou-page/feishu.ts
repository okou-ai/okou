import { larkOfficialContract } from "@okouai/api-contracts/client/lark-official";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  FEISHU_PLATFORMS,
  type FeishuPlatform,
} from "@okouai/core/feishu-platform";
import {
  detachedNavigateTo$,
  pathname$,
  replacePathSilently$,
} from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { createZoomableImageCanvasSignals } from "../zoomable-image-canvas.ts";
import { command, computed, state } from "ccstate";
import {
  feishuConnectContract,
  larkConnectContract,
} from "@okouai/api-contracts/client/feishu-connect";
import type {
  FeishuConnectStatus,
  FeishuInstallationStatus,
} from "@okouai/api-contracts/contracts/feishu-connect";
import { toast } from "@okouai/ui/components/ui/sonner";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { i18n } from "../../i18n/index.ts";

export const feishuPlatform$ = computed((get): FeishuPlatform => {
  const path = get(pathname$);
  return path.startsWith(`${FEISHU_PLATFORMS.lark.settingsPath}/`) ||
    path === FEISHU_PLATFORMS.lark.settingsPath ||
    path === FEISHU_PLATFORMS.lark.callbackPath
    ? "lark"
    : "feishu";
});

export function feishuPlatformName(platform: FeishuPlatform): string {
  return i18n.t(($) => {
    return $.chat.origins[platform];
  });
}

const reload$ = state(0);
const internalSetupActive$ = state(false);
const internalSetupExisting$ = state(false);
const internalSetupInstallationId$ = state<string | null>(null);
const internalUninstallInstallationId$ = state<string | null>(null);
const internalSetupStep$ = state<FeishuSetupStep>("create");
const internalSetupForm$ = state<FeishuSetupInput>({
  appId: "",
  appSecret: "",
  verificationToken: "",
  encryptKey: "",
});
const internalGuideImageIndex$ = state(0);
export const feishuGuideCanvas = createZoomableImageCanvasSignals();
const internalRevealedCredentials$ = state<readonly (keyof FeishuSetupInput)[]>(
  [],
);

export const feishuGuideImageIndex$ = computed((get) => {
  return get(internalGuideImageIndex$);
});
export const feishuRevealedCredentials$ = computed((get) => {
  return get(internalRevealedCredentials$);
});
export const setFeishuGuideImageIndex$ = command(({ set }, index: number) => {
  set(internalGuideImageIndex$, index);
});
export const toggleFeishuCredentialVisibility$ = command(
  ({ set }, field: keyof FeishuSetupInput) => {
    set(internalRevealedCredentials$, (fields) => {
      return fields.includes(field)
        ? fields.filter((item) => {
            return item !== field;
          })
        : [...fields, field];
    });
  },
);
const resetFeishuSetupPresentation$ = command(({ set }) => {
  set(internalGuideImageIndex$, 0);
  set(internalRevealedCredentials$, []);
});
export const FEISHU_SETUP_STEPS = [
  "create",
  "credentials",
  "tokens",
  "redirect",
  "permissions",
  "events",
  "publish",
] as const satisfies readonly FeishuSetupStep[];

export const feishuCustomEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[
    FEISHU_PLATFORMS[get(feishuPlatform$)].featureSwitch
  ];
});

interface FeishuWorkspaceStatus {
  readonly isAdmin: boolean;
  readonly installations: FeishuBotInstallation[];
}

export interface FeishuBotInstallation extends Pick<
  FeishuInstallationStatus,
  | "canManage"
  | "isConnected"
  | "connectedUserName"
  | "appId"
  | "botName"
  | "botAvatarUrl"
  | "callbackUrl"
  | "oauthScopes"
  | "callbackVerified"
  | "messageReceived"
  | "tenantKey"
  | "tenantName"
> {
  readonly id: string | null;
  readonly connectUrl: string | null;
  readonly oauthRedirectUrl: string | null;
  readonly setupCompleted: boolean;
}

function toFeishuBotInstallation(
  data: FeishuBotInstallation,
): FeishuBotInstallation {
  return {
    canManage: data.canManage,
    id: data.id,
    isConnected: data.isConnected,
    connectedUserName: data.connectedUserName ?? null,
    appId: data.appId,
    botName: data.botName,
    botAvatarUrl: data.botAvatarUrl,
    callbackUrl: data.callbackUrl,
    oauthScopes: data.oauthScopes,
    connectUrl: data.connectUrl,
    oauthRedirectUrl: data.oauthRedirectUrl,
    callbackVerified: data.callbackVerified,
    setupCompleted: data.setupCompleted,
    messageReceived: data.messageReceived,
    tenantKey: data.tenantKey,
    tenantName: data.tenantName,
  };
}

export const feishuOrgData$ = computed(
  async (get): Promise<FeishuWorkspaceStatus> => {
    get(reload$);
    if (!(await get(feishuCustomEnabled$))) {
      return { isAdmin: false, installations: [] };
    }
    const client = get(apiClient$)(
      get(feishuPlatform$) === "lark"
        ? larkConnectContract
        : feishuConnectContract,
    );
    const { body: data } = await accept(client.getStatus({}), [200]);
    if (data.installations) {
      return {
        isAdmin: data.isAdmin,
        installations: data.installations.map((installation) => {
          return toFeishuBotInstallation({
            ...installation,
            connectUrl: installation.connectUrl ?? null,
            oauthRedirectUrl: installation.oauthRedirectUrl ?? null,
            setupCompleted:
              installation.setupCompleted ?? installation.messageReceived,
          });
        }),
      };
    }
    if (!data.isInstalled || !data.appId || !data.callbackUrl) {
      return { isAdmin: data.isAdmin, installations: [] };
    }
    return {
      isAdmin: data.isAdmin,
      installations: [
        toFeishuBotInstallation({
          ...data,
          id: data.installationId ?? null,
          appId: data.appId,
          callbackUrl: data.callbackUrl,
          connectUrl: data.connectUrl ?? null,
          oauthRedirectUrl: data.oauthRedirectUrl ?? null,
          setupCompleted: data.messageReceived,
        }),
      ],
    };
  },
);

const internalInstallations$ = state<FeishuBotInstallation[] | null>(null);

export const feishuInstallations$ = computed(async (get) => {
  return (await get(feishuOrgData$)).installations;
});

export const disconnectFeishuOrg$ = command(
  async ({ get, set }, installationId: string | null, signal: AbortSignal) => {
    const client = get(apiClient$)(
      get(feishuPlatform$) === "lark"
        ? larkConnectContract
        : feishuConnectContract,
    );
    if (installationId) {
      await accept(
        client.disconnectInstallation({
          params: { installationId },
          fetchOptions: { signal },
        }),
        [200],
      );
    } else {
      await accept(
        client.disconnect({
          fetchOptions: { signal },
        }),
        [200],
      );
    }
    signal.throwIfAborted();
    set(reload$, (value) => {
      return value + 1;
    });
    toast.success(
      i18n.t(
        ($) => {
          return $.connectors.providerSettings.feishuLark.toasts.disconnected;
        },
        { provider: feishuPlatformName(get(feishuPlatform$)) },
      ),
    );
  },
);

export interface FeishuSetupInput {
  readonly appId: string;
  readonly appSecret: string;
  readonly verificationToken: string;
  readonly encryptKey: string;
}

export type FeishuSetupStep =
  | "create"
  | "credentials"
  | "tokens"
  | "redirect"
  | "permissions"
  | "events"
  | "publish";

export const feishuSetupActive$ = computed((get) => {
  return get(internalSetupActive$);
});

export const feishuSetupStep$ = computed((get) => {
  return get(internalSetupStep$);
});

export const feishuSetupExisting$ = computed((get) => {
  return get(internalSetupExisting$);
});

export const feishuSetupInstallationId$ = computed((get) => {
  return get(internalSetupInstallationId$);
});

export const feishuUninstallInstallationId$ = computed((get) => {
  return get(internalUninstallInstallationId$);
});

export const feishuSetupForm$ = computed((get) => {
  return get(internalSetupForm$);
});

export const initializeFeishuSetup$ = command(
  (
    { set },
    initial: Pick<FeishuSetupInput, "appId"> & {
      readonly step: FeishuSetupStep;
      readonly installationId?: string | null;
    },
  ) => {
    const { step, installationId, ...formDefaults } = initial;
    set(resetFeishuSetupPresentation$);
    set(internalSetupExisting$, installationId !== undefined);
    set(internalSetupInstallationId$, installationId ?? null);
    set(internalSetupStep$, step);
    set(internalSetupForm$, {
      ...formDefaults,
      appSecret: "",
      verificationToken: "",
      encryptKey: "",
    });
    set(internalSetupActive$, true);
  },
);

export const closeFeishuSetup$ = command(({ get, set }) => {
  set(
    detachedNavigateTo$,
    get(feishuPlatform$) === "lark"
      ? ROUTES.settingsLark
      : ROUTES.settingsFeishu,
  );
});

export const advanceFeishuSetupStep$ = command(({ set }) => {
  set(resetFeishuSetupPresentation$);
  set(internalSetupStep$, (step) => {
    const index = FEISHU_SETUP_STEPS.indexOf(step);
    return FEISHU_SETUP_STEPS[index + 1] ?? step;
  });
});

export const goBackFeishuSetupStep$ = command(({ set }) => {
  set(resetFeishuSetupPresentation$);
  set(internalSetupStep$, (step) => {
    const index = FEISHU_SETUP_STEPS.indexOf(step);
    return index > 0 ? (FEISHU_SETUP_STEPS[index - 1] ?? step) : step;
  });
});

export const selectFeishuReviewStep$ = command(
  ({ set }, step: FeishuSetupStep) => {
    set(resetFeishuSetupPresentation$);
    set(internalSetupStep$, step);
  },
);

export const updateFeishuSetupForm$ = command(
  ({ set }, update: Partial<FeishuSetupInput>) => {
    set(internalSetupForm$, (previous) => {
      return { ...previous, ...update };
    });
  },
);

export const setupFeishuOrg$ = command(
  async (
    { get, set },
    input: FeishuSetupInput & {
      readonly installationId?: string;
      readonly createNew?: boolean;
    },
    signal: AbortSignal,
  ): Promise<FeishuConnectStatus> => {
    const form = get(internalSetupForm$);
    const client = get(apiClient$)(
      get(feishuPlatform$) === "lark"
        ? larkConnectContract
        : feishuConnectContract,
    );
    const result = await accept(
      client.setup({
        body: input,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    if (get(internalSetupActive$) && get(internalSetupForm$) === form) {
      set(internalSetupExisting$, true);
      set(
        internalSetupInstallationId$,
        result.body.installationId ?? input.installationId ?? null,
      );
      set(advanceFeishuSetupStep$);
      const installationId = get(internalSetupInstallationId$);
      if (installationId) {
        // Keep the active draft and route lifetime while making setup resumable.
        set(
          replacePathSilently$,
          get(feishuPlatform$) === "lark"
            ? ROUTES.settingsLarkSetupBot
            : ROUTES.settingsFeishuSetupBot,
          { installationId },
        );
      }
    }
    set(reload$, (value) => {
      return value + 1;
    });
    return result.body;
  },
);

export const checkFeishuAppIdAvailable$ = command(
  async ({ get, set }, appId: string, signal: AbortSignal): Promise<void> => {
    const form = get(internalSetupForm$);
    const client = get(apiClient$)(
      get(feishuPlatform$) === "lark"
        ? larkConnectContract
        : feishuConnectContract,
    );
    await accept(
      client.checkAppId({
        query: { appId },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    if (get(internalSetupActive$) && get(internalSetupForm$) === form) {
      set(advanceFeishuSetupStep$);
    }
  },
);

export const completeFeishuInstallationSetup$ = command(
  async ({ get, set }, installationId: string, signal: AbortSignal) => {
    const form = get(internalSetupForm$);
    const client = get(apiClient$)(
      get(feishuPlatform$) === "lark"
        ? larkConnectContract
        : feishuConnectContract,
    );
    const result = await accept(
      client.updateInstallation({
        params: { installationId },
        body: { setupCompleted: true },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(reload$, (value) => {
      return value + 1;
    });
    toast.success(
      i18n.t(
        ($) => {
          return $.connectors.providerSettings.feishuLark.toasts.botInstalled;
        },
        { provider: feishuPlatformName(get(feishuPlatform$)) },
      ),
    );
    if (!get(internalSetupActive$) || get(internalSetupForm$) !== form) {
      return;
    }
    if (!result.body.isConnected && result.body.connectUrl) {
      const url = new URL(result.body.connectUrl);
      url.searchParams.set("callbackTarget", "app");
      set(resetFeishuSettingsUi$);
      window.location.assign(url.toString());
      return;
    }
    set(closeFeishuSetup$);
  },
);

export const uninstallFeishuInstallation$ = command(
  async ({ get, set }, installationId: string, signal: AbortSignal) => {
    const client = get(apiClient$)(
      get(feishuPlatform$) === "lark"
        ? larkConnectContract
        : feishuConnectContract,
    );
    await accept(
      client.removeInstallation({
        params: { installationId },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(reload$, (value) => {
      return value + 1;
    });
    toast.success(
      i18n.t(
        ($) => {
          return $.connectors.providerSettings.feishuLark.toasts.botUninstalled;
        },
        { provider: feishuPlatformName(get(feishuPlatform$)) },
      ),
    );
    set(internalUninstallInstallationId$, null);
  },
);

export const setFeishuUninstallInstallationId$ = command(
  ({ set }, installationId: string | null) => {
    set(internalUninstallInstallationId$, installationId);
  },
);

export const reloadFeishuInstallations$ = command(({ set }) => {
  set(reload$, (value) => {
    return value + 1;
  });
});

const onFeishuChanged$ = command(async ({ get, set }, signal: AbortSignal) => {
  const previous = get(internalInstallations$);
  set(reloadFeishuInstallations$);
  const next = await get(feishuInstallations$);
  signal.throwIfAborted();
  set(internalInstallations$, next);
  if (
    previous?.some((installation) => {
      return (
        !installation.isConnected &&
        next.some((candidate) => {
          return (
            (candidate.id ?? candidate.appId) ===
              (installation.id ?? installation.appId) && candidate.isConnected
          );
        })
      );
    })
  ) {
    toast.success(
      i18n.t(
        ($) => {
          return $.connectors.providerSettings.feishuLark.toasts.connected;
        },
        { provider: feishuPlatformName(get(feishuPlatform$)) },
      ),
    );
  }
  return false;
});

export const showFeishuSettingsResult$ = command(({ get }) => {
  const params = new URLSearchParams(window.location.search);
  const error = params.get("error");
  if (error) {
    toast.error(error);
  } else if (params.get("status") === "connected") {
    toast.success(
      i18n.t(
        ($) => {
          return $.connectors.providerSettings.feishuLark.toasts.connected;
        },
        { provider: feishuPlatformName(get(feishuPlatform$)) },
      ),
    );
  } else {
    return;
  }
  window.history.replaceState({}, "", window.location.pathname);
});

export const startFeishuSettingsRealtime$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const current = await get(feishuInstallations$);
    signal.throwIfAborted();
    set(internalInstallations$, current);

    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "feishu:changed",
        loopCommand$: onFeishuChanged$,
      },
      signal,
    );
  },
);

export const resetFeishuSettingsUi$ = command(({ set }) => {
  set(resetFeishuSetupPresentation$);
  set(internalSetupActive$, false);
  set(internalSetupExisting$, false);
  set(internalSetupInstallationId$, null);
  set(internalUninstallInstallationId$, null);
  set(internalInstallations$, null);
  set(internalSetupStep$, "create");
  set(internalSetupForm$, {
    appId: "",
    appSecret: "",
    verificationToken: "",
    encryptKey: "",
  });
});

export const larkOfficialEnabled$ = computed(async (get) => {
  return (
    get(feishuPlatform$) === "lark" &&
    (await get(featureSwitches$))[FeatureSwitchKey.LarkOfficialBot]
  );
});

export const larkOfficialData$ = computed(async (get) => {
  get(reload$);
  if (!(await get(larkOfficialEnabled$))) {
    return null;
  }
  const client = get(apiClient$)(larkOfficialContract);
  return (await accept(client.getStatus({}), [200])).body;
});

export class LarkOfficialPopupBlockedError extends Error {
  constructor() {
    super(
      i18n.t(($) => {
        return $.connectors.providerSettings.lark.official.popupBlocked;
      }),
    );
    this.name = "LarkOfficialPopupBlockedError";
  }
}

export const connectLarkOfficial$ = command(
  async ({ get }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const popup = window.open("about:blank", "_blank");
    if (!popup) {
      throw new LarkOfficialPopupBlockedError();
    }
    popup.opener = null;
    const close = () => {
      popup.close();
    };
    signal.addEventListener("abort", close, { once: true });
    let handedOff = false;
    using _popup = {
      [Symbol.dispose]() {
        signal.removeEventListener("abort", close);
        if (!handedOff && !popup.closed) {
          popup.close();
        }
      },
    };
    const client = get(apiClient$)(larkOfficialContract);
    const result = await accept(
      client.connect({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    popup.location.replace(result.body.authorizationUrl);
    handedOff = true;
  },
);

export const disconnectLarkOfficial$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const client = get(apiClient$)(larkOfficialContract);
    await accept(
      client.disconnect({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    set(reloadFeishuInstallations$);
    await get(larkOfficialData$);
    signal.throwIfAborted();
  },
);
