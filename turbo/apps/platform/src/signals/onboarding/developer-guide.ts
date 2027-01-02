import { command, computed } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  replaceSearchParams$,
  searchParams$,
  detachedNavigateTo$,
} from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { createDevicePresenceScope } from "../computer-presence.ts";
import { ownedLiveDevices$ } from "../remote-device-directory.ts";
import { createRemoteHostDetail } from "../remote-devices.ts";
import { computers$ } from "../computer-signals.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { isFreeBillingPlan$ } from "../okou-page/billing.ts";
import { defaultBuiltinConnectorAccountOptions } from "../okou-page/settings/connector-account-dialogs.ts";
import {
  connectBuiltinDirectly$,
  getBuiltinConnectorStatusDirectConnectMethod,
  setSelectedBuiltinConnectorSlug$,
} from "../okou-page/settings/connectors.ts";
import { personalAccountGroups } from "../okou-page/personal-accounts.ts";
import { openPersonalSignIn$ } from "../okou-page/subscription-linking.ts";
import { thirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import {
  connectorCatalogItemsForSlugs,
  withBuiltinConnectorDefaults,
} from "../external/connectors.ts";

export function isBuilderFlowParam(flow: string | null | undefined): boolean {
  return flow === "builder" || flow === "developer";
}

export const developerTasksEnabled$ = computed(async (get) => {
  if (window.okouDesktop) {
    return false;
  }
  const switches = await get(featureSwitches$);
  return switches[FeatureSwitchKey.DeveloperTaskOnboarding];
});

export const developerApps = ["github", "slack", "vercel"] as const;
export type DeveloperApp = (typeof developerApps)[number];
export const developerConnectors$ = withBuiltinConnectorDefaults(
  connectorCatalogItemsForSlugs(
    computed(() => {
      return developerApps;
    }),
  ),
);

const developerPlanTypes = [
  "claude-code-oauth-token",
  "codex-oauth-token",
  "antigravity",
] as const;
type DeveloperPlanType = (typeof developerPlanTypes)[number];

/** The member's own subscriptions, and whether each one is signed in. */
export const developerPlans$ = computed(async (get) => {
  const [features, accounts] = await Promise.all([
    get(featureSwitches$),
    get(thirdPartySubscriptions$),
  ]);
  const groups = personalAccountGroups(accounts, features);
  return developerPlanTypes.flatMap((type) => {
    const group = groups[type];
    return group
      ? [
          {
            type,
            connected: group.accounts.some((account) => {
              return !account.needsReconnect;
            }),
          },
        ]
      : [];
  });
});

export const connectDeveloperPlan$ = command(
  async (
    { set },
    type: DeveloperPlanType,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(openPersonalSignIn$, type, { mode: "connect" }, signal);
  },
);

// An unreachable presence service must not hold the list back for good.
const guidePresence = createDevicePresenceScope({ settleTimeoutMs: 5000 });
export const developerPresenceSettled$ = guidePresence.settled$;

const readable$ = computed(() => {
  return Promise.resolve(true);
});
const ownedComputers$ = computed(async (get) => {
  return (await get(ownedLiveDevices$)).flatMap((device) => {
    const connection = device.connections.find((c) => {
      return c.id === device.id && c.kind !== "android";
    });
    return connection
      ? [
          {
            id: device.id,
            name: device.displayName,
            connection,
            // Only labels the system, so a failed read leaves the row usable.
            host$: createRemoteHostDetail(device.id, readable$),
          },
        ]
      : [];
  });
});

export const developerComputers$ = computed(async (get) => {
  const online = get(guidePresence.onlineMap$);
  const [owned, computers] = await Promise.all([
    get(ownedComputers$),
    get(computers$),
  ]);
  return Promise.all(
    owned.map(async (computer) => {
      // Older API versions omit the presence target.
      const legacy =
        computer.connection.presence === undefined
          ? computers.get(computer.id)
          : undefined;
      return {
        ...computer,
        online: legacy
          ? await get(legacy.online$)
          : (online.get(computer.id) ?? null),
      };
    }),
  );
});
export type DeveloperComputer = Awaited<
  ReturnType<typeof developerComputers$.read>
>[number];

export const clientCommands = {
  codex: "codex mcp add okou --url https://okou.ai/mcp",
  claude: "claude mcp add --transport http okou https://okou.ai/mcp",
  cursor: '{"mcpServers":{"okou":{"url":"https://okou.ai/mcp"}}}',
  t3: "https://okou.ai/mcp",
} as const;
export const developerClients = ["codex", "claude", "cursor", "t3"] as const;
export type DeveloperClient = (typeof developerClients)[number];
type DeveloperGoal = "remote" | "apps";
export type DeveloperStage =
  "cloud" | "theme" | "goals" | "who" | "mcp" | "device" | "prompt" | "apps";

const GUIDE_PARAMS = [
  "devCloud",
  "devGoal",
  "devMode",
  "devStage",
  "devTool",
  "devComputer",
  "devApp",
  "devTask",
  "devCopied",
  "devOs",
  "devWait",
  "devAdd",
] as const;

function pick<T extends string>(value: string | null, options: readonly T[]) {
  return options.find((option) => {
    return option === value;
  });
}

// Free members see the cloud computer first; paid members start on theme.
const developerStart$ = computed((get): "cloud" | "theme" => {
  return get(searchParams$).get("devCloud") === "1" ? "cloud" : "theme";
});

// All Builder onboarding selections live in URL searchParams so reloads and
// OAuth round-trips keep the user's place with zero in-memory state().
export const developerTarget$ = computed((get) => {
  const params = get(searchParams$);
  const computerId = params.get("devComputer") || null;
  const app = pick(params.get("devApp"), developerApps) ?? null;
  return { computerId, app } as const;
});

/** A later step requires the URL choice made before it. */
function reachableStage(
  requested: DeveloperStage,
  goal: DeveloperGoal | null,
  computerId: string | null,
): DeveloperStage {
  if (requested === "cloud" || requested === "theme" || requested === "goals") {
    return requested;
  }
  if (!goal) {
    return "goals";
  }
  if (goal === "apps") {
    return requested === "mcp" ? "mcp" : "apps";
  }
  if (requested === "apps") {
    return "who";
  }
  if (requested === "prompt" && !computerId) {
    return "device";
  }
  return requested;
}

export const developerGuide$ = computed((get) => {
  const params = get(searchParams$);
  const goal = pick(params.get("devGoal"), ["remote", "apps"]) ?? null;
  const client = pick(params.get("devTool"), developerClients) ?? "codex";
  const self = goal !== "apps" && params.get("devMode") === "self";
  const requested =
    pick<DeveloperStage>(params.get("devStage"), [
      "cloud",
      "theme",
      "goals",
      "who",
      "mcp",
      "device",
      "prompt",
      "apps",
    ]) ?? get(developerStart$);
  const stage = reachableStage(
    requested,
    goal,
    get(developerTarget$).computerId,
  );
  return { goal, client, self, stage } as const;
});

export const selectDeveloperClient$ = command(
  ({ get, set }, client: DeveloperClient) => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("devTool", client);
    set(replaceSearchParams$, params);
  },
);

/**
 * Counts from the role question. Until a task is chosen the longest path
 * stands in, so the bar only ever moves forward.
 */
export const developerProgress$ = computed((get) => {
  const { stage, goal, self } = get(developerGuide$);
  // Opening a computer yourself needs no MCP connection and no prompt.
  const path: Readonly<Record<DeveloperGoal, readonly DeveloperStage[]>> = {
    remote: self ? ["who", "device"] : ["who", "mcp", "device", "prompt"],
    apps: ["mcp", "apps", "prompt"],
  };
  const steps: readonly DeveloperStage[] = [
    ...(get(developerStart$) === "cloud" || stage === "cloud"
      ? (["cloud"] as const)
      : []),
    "theme",
    "goals",
    ...path[goal ?? "remote"],
  ];
  // An app's prompt stays on the app stage, keyed by devApp in the URL.
  const current =
    stage === "apps" && get(developerTarget$).app ? "prompt" : stage;
  return { current: steps.indexOf(current) + 2, total: steps.length + 1 };
});

type Role = "source_first" | "builder";

export const onboardingRole$ = computed((get): Role | null => {
  const role = get(searchParams$).get("devRole");
  if (role === "source_first") {
    return "source_first";
  }
  if (isBuilderFlowParam(role)) {
    return "builder";
  }
  return null;
});

export const pickOnboardingRole$ = command(({ get, set }, role: Role) => {
  const params = new URLSearchParams(get(searchParams$));
  params.set("devRole", role);
  set(replaceSearchParams$, params);
});

export const selectOnboardingRole$ = command(
  ({ get, set }, role: Role | "choose") => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("flow", role);
    params.delete("devRole");
    for (const key of GUIDE_PARAMS) {
      params.delete(key);
    }
    set(detachedNavigateTo$, ROUTES.onboarding, { searchParams: params });
  },
);

interface GuideStep {
  readonly stage: DeveloperStage;
  readonly goal?: DeveloperGoal;
  readonly self?: boolean;
}

export const navigateDeveloperGuide$ = command(
  ({ get, set }, { stage, goal, self }: GuideStep) => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("flow", "builder");
    params.set("devStage", stage);
    params.delete("devRole");
    params.delete("devTask");
    params.delete("devCopied");
    params.delete("devAdd");
    params.delete("devWait");
    if (stage === "cloud" || stage === "theme" || stage === "goals") {
      params.delete("devGoal");
      params.delete("devMode");
      params.delete("devComputer");
      params.delete("devApp");
    }
    if (goal) {
      params.set("devGoal", goal);
      params.delete("devMode");
      params.delete("devComputer");
      params.delete("devApp");
    }
    if (self !== undefined) {
      params.set("devMode", self ? "self" : "agent");
    }
    set(detachedNavigateTo$, ROUTES.onboardingExperience, {
      searchParams: params,
    });
  },
);

const previousStage$ = computed((get): DeveloperStage | null => {
  const { stage, goal, self } = get(developerGuide$);
  switch (stage) {
    case "cloud": {
      return null;
    }
    case "theme": {
      return get(developerStart$) === "cloud" ? "cloud" : null;
    }
    case "goals": {
      return "theme";
    }
    case "who": {
      return "goals";
    }
    case "mcp": {
      return goal === "apps" ? "goals" : "who";
    }
    case "device": {
      return self ? "who" : "mcp";
    }
    case "prompt": {
      return "device";
    }
    case "apps": {
      return "mcp";
    }
  }
});

export const developerBack$ = computed(() => {
  return true;
});

function onlineIds(rows: readonly DeveloperComputer[]) {
  return rows
    .filter((row) => {
      return row.online;
    })
    .map((row) => {
      return row.id;
    });
}

// The computers that were already online when the member chose to add one.
const knownComputers$ = computed((get): readonly string[] | null => {
  const params = get(searchParams$);
  if (!params.has("devAdd")) {
    return null;
  }
  const raw = params.get("devAdd");
  return raw ? raw.split(",").filter(Boolean) : [];
});

export const addDeveloperComputer$ = command(
  ({ get, set }, rows: readonly DeveloperComputer[] | null) => {
    const params = new URLSearchParams(get(searchParams$));
    params.delete("devWait");
    if (rows) {
      params.set("devAdd", onlineIds(rows).join(","));
    } else {
      params.delete("devAdd");
    }
    set(replaceSearchParams$, params);
  },
);

/** Setup shows for a first computer, or for another until it comes online. */
export const addingDeveloperComputer$ = computed(async (get) => {
  const known = get(knownComputers$);
  const rows = await get(developerComputers$);
  return (
    rows.length === 0 ||
    (known !== null &&
      onlineIds(rows).every((id) => {
        return known.includes(id);
      }))
  );
});

export const goBackInDeveloperGuide$ = command(({ get, set }) => {
  if (get(developerTarget$).app) {
    set(chooseDeveloperApp$, null);
    return;
  }
  if (get(knownComputers$) !== null) {
    set(addDeveloperComputer$, null);
    return;
  }
  const stage = get(previousStage$);
  if (stage) {
    set(navigateDeveloperGuide$, { stage });
  } else {
    set(selectOnboardingRole$, "choose");
  }
});

/** Waiting only makes sense once the installer or command was picked up. */
export const developerInstallStarted$ = computed((get) => {
  return get(searchParams$).get("devWait") === "1";
});
export const startDeveloperInstall$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.set("devWait", "1");
  set(replaceSearchParams$, params);
});
export const developerSystem$ = computed((get): "mac" | "linux" => {
  return get(searchParams$).get("devOs") === "linux" ? "linux" : "mac";
});
export const selectDeveloperSystem$ = command(
  ({ get, set }, system: "mac" | "linux") => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("devOs", system);
    params.delete("devWait");
    set(replaceSearchParams$, params);
  },
);

export const selectDeveloperComputer$ = command(
  ({ get, set }, computer: Pick<DeveloperComputer, "id">) => {
    const params = new URLSearchParams(get(searchParams$));
    params.delete("devAdd");
    params.delete("devWait");
    params.set("devComputer", computer.id);
    set(replaceSearchParams$, params);
  },
);

export const continueWithDeveloperComputer$ = command(
  ({ get, set }, computer: DeveloperComputer) => {
    const { self } = get(developerGuide$);
    set(selectDeveloperComputer$, computer);
    if (!self) {
      set(navigateDeveloperGuide$, { stage: "prompt" });
    }
  },
);

/** The chosen computer, or the only one that can be opened right now. */
export const selectedDeveloperComputer$ = computed(async (get) => {
  const { computerId } = get(developerTarget$);
  const ready = (await get(developerComputers$)).filter((row) => {
    return row.online === true;
  });
  return (
    ready.find((row) => {
      return row.id === computerId;
    }) ?? (ready.length === 1 ? ready[0] : undefined)
  );
});

/** Resolves the selected computer's display name from live devices (URL keeps only its UUID). */
export const promptDeveloperComputer$ = computed(async (get) => {
  const { computerId } = get(developerTarget$);
  if (!computerId) {
    return undefined;
  }
  const owned = await get(ownedComputers$);
  return owned.find((row) => {
    return row.id === computerId;
  });
});

export const chooseDeveloperApp$ = command(
  ({ get, set }, app: DeveloperApp | null) => {
    const params = new URLSearchParams(get(searchParams$));
    params.delete("devTask");
    params.delete("devCopied");
    if (app) {
      params.set("devApp", app);
    } else {
      params.delete("devApp");
    }
    set(replaceSearchParams$, params);
  },
);

/**
 * Opens the app's authorization from the click itself, then its prompt. An
 * account that needs a decision first goes through the shared connect dialog.
 */
export const connectDeveloperApp$ = command(
  async (
    { get, set },
    app: DeveloperApp,
    item: PlatformConnectorCatalogStatusItem,
    signal: AbortSignal,
  ): Promise<void> => {
    const direct = getBuiltinConnectorStatusDirectConnectMethod(item);
    const options = defaultBuiltinConnectorAccountOptions(item);
    if (!direct || !options) {
      set(setSelectedBuiltinConnectorSlug$, app);
      return;
    }
    const connected = await set(
      connectBuiltinDirectly$,
      item,
      direct,
      options,
      signal,
    );
    signal.throwIfAborted();
    // The member may have gone back while the authorization was open.
    if (connected && get(developerGuide$).stage === "apps") {
      set(chooseDeveloperApp$, app);
    }
  },
);

export const selectedTask$ = computed((get) => {
  return get(searchParams$).get("devTask");
});
// Continue waits for the prompt on screen, so a new task starts over.
export const promptCopied$ = computed((get) => {
  return get(searchParams$).get("devCopied") === "1";
});
export const selectTask$ = command(({ get, set }, value: string) => {
  const params = new URLSearchParams(get(searchParams$));
  params.set("devTask", value);
  params.delete("devCopied");
  set(replaceSearchParams$, params);
});
export const markPromptCopied$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.set("devCopied", "1");
  set(replaceSearchParams$, params);
});

/** The panel Home opens beside the new chat, or none for an app task. */
export const developerPanel$ = computed((get) => {
  const { goal } = get(developerGuide$);
  const { computerId } = get(developerTarget$);
  if (goal === "apps" || !computerId) {
    return null;
  }
  return panelParams({ type: "node", deviceId: computerId });
});

export const enterDeveloperGuide$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { hasOrg } = await get(onboardingStatus$);
    signal.throwIfAborted();
    const free = !hasOrg || (await get(isFreeBillingPlan$));
    signal.throwIfAborted();
    const current = get(searchParams$);
    const next = new URLSearchParams(current);
    let changed = false;
    if (free && next.get("devCloud") !== "1") {
      next.set("devCloud", "1");
      changed = true;
    }
    if (!next.has("devStage")) {
      next.set("devStage", free ? "cloud" : "theme");
      changed = true;
    }
    if (changed) {
      set(replaceSearchParams$, next);
    }
    const { stage } = get(developerGuide$);
    if (stage === "device") {
      set(guidePresence.start$, signal);
    }
  },
);
