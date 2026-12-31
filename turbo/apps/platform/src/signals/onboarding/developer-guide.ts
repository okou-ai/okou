import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { command, computed, state } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  replaceSearchParams$,
  searchParams$,
  detachedNavigateTo$,
} from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { remoteDeviceDirectory$ } from "../remote-device-directory.ts";
import { subscribeRemoteDeviceStatus$ } from "../remote-devices.ts";
import { computers$ } from "../computer-signals.ts";
import {
  catalogComputers$,
  catalogRows,
  retryCatalog$,
} from "../agent-catalog.ts";
import { createAgentPanel } from "../remote-agent.ts";
import { isFreeBillingPlan$ } from "../okou-page/billing.ts";
import { linkableSubscriptions$ } from "../okou-page/subscription-linking.ts";
import { openAntigravitySignIn$ } from "../okou-page/settings/antigravity-device-auth.ts";
import { openClaudeCodeDeviceAuthDialogPersonal$ } from "../okou-page/settings/claude-code-device-auth.ts";
import { openCodexDeviceAuthDialogPersonal$ } from "../okou-page/settings/codex-device-auth.ts";
import { thirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import {
  connectorCatalogItemsForSlugs,
  withBuiltinConnectorDefaults,
} from "../external/connectors.ts";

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

/** The member's own subscriptions, and whether each one is signed in. */
export const developerPlans$ = computed(async (get) => {
  const [types, { subscriptions }] = await Promise.all([
    get(linkableSubscriptions$),
    get(thirdPartySubscriptions$),
  ]);
  return types.map((type) => {
    return {
      type,
      connected: subscriptions.some((account) => {
        return account.type === type && !account.needsReconnect;
      }),
    };
  });
});

export const connectDeveloperPlan$ = command(
  async (
    { set },
    type: PersonalSubscriptionProviderType,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const args = { mode: "connect" as const };
    if (type === "codex-oauth-token") {
      await set(openCodexDeviceAuthDialogPersonal$, args, signal);
    } else if (type === "antigravity") {
      await set(openAntigravitySignIn$, args, signal);
    } else {
      await set(openClaudeCodeDeviceAuthDialogPersonal$, args, signal);
    }
  },
);

export const developerComputers$ = computed(async (get) => {
  const [devices, computers] = await Promise.all([
    get(remoteDeviceDirectory$),
    get(computers$),
  ]);
  const owned = devices.flatMap((device) => {
    if (device.sharedWithMe) {
      return [];
    }
    const connections = device.connections.filter((c) => {
      return c.kind !== "android";
    });
    const connection =
      connections.find((c) => {
        return c.supportsAgent && c.supportsTerminal;
      }) ?? connections[0];
    return connection
      ? [{ id: device.id, name: device.displayName, connection }]
      : [];
  });
  return Promise.all(
    owned.map(async (computer) => {
      const signals = computers.get(computer.connection.id);
      const host = signals ? await get(signals.host$) : null;
      return {
        ...computer,
        os: host?.osVersion ?? null,
        online: host ? host.status === "online" : null,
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
type DeveloperGoal = "remote" | "phone" | "apps";
export type DeveloperStage =
  "cloud" | "goals" | "who" | "mcp" | "device" | "sessions" | "prompt" | "apps";

// Free members see the cloud computer first. Everyone else starts with a task.
const start$ = state<"cloud" | "goals">("goals");

interface DeveloperTarget {
  readonly computer: { readonly id: string; readonly name: string } | null;
  readonly session: {
    readonly id: string;
    readonly name: string;
    readonly folder: string;
    readonly agent: AgentSession["agent"];
  } | null;
  readonly app: DeveloperApp | null;
}
type AgentSession = ReturnType<typeof catalogRows>[number];
const noTarget: DeveloperTarget = Object.freeze({
  computer: null,
  session: null,
  app: null,
});
const target$ = state<DeveloperTarget>(noTarget);
export const developerTarget$ = computed((get) => {
  return get(target$);
});

function pick<T extends string>(value: string | null, options: readonly T[]) {
  return options.find((option) => {
    return option === value;
  });
}

/** A later step needs the choice made before it, which a reload forgets. */
function reachableStage(
  requested: DeveloperStage,
  goal: DeveloperGoal | null,
  target: DeveloperTarget,
): DeveloperStage {
  if (requested === "cloud" || requested === "goals") {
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
  const late = requested === "sessions" || requested === "prompt";
  if (late && !target.computer) {
    return "device";
  }
  if (requested === "sessions" && goal === "remote") {
    return "device";
  }
  return requested === "prompt" && goal === "phone" && !target.session
    ? "sessions"
    : requested;
}

// Only navigation choices go in the URL. Computers, sessions and accounts are
// read again on entry, and no copy action proves a successful connection.
export const developerGuide$ = computed((get) => {
  const params = get(searchParams$);
  const goal = pick(params.get("devGoal"), ["remote", "phone", "apps"]) ?? null;
  const client = pick(params.get("devTool"), developerClients) ?? "codex";
  const self = goal !== "apps" && params.get("devMode") === "self";
  const requested =
    pick<DeveloperStage>(params.get("devStage"), [
      "cloud",
      "goals",
      "who",
      "mcp",
      "device",
      "sessions",
      "prompt",
      "apps",
    ]) ?? get(start$);
  const stage = reachableStage(requested, goal, get(target$));
  return { goal, client, self, stage } as const;
});

export const selectDeveloperClient$ = command(
  ({ get, set }, client: DeveloperClient) => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("devTool", client);
    set(replaceSearchParams$, params);
  },
);

type Role = "source_first" | "developer";
const pendingRole$ = state<Role | null>(null);

export const onboardingRole$ = computed((get) => {
  return get(pendingRole$);
});

export const pickOnboardingRole$ = command(({ set }, role: Role) => {
  set(pendingRole$, role);
});

export const selectOnboardingRole$ = command(
  ({ get, set }, role: Role | "choose") => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("flow", role);
    for (const key of ["devGoal", "devMode", "devStage", "devTool"]) {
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
    params.set("flow", "developer");
    params.set("devStage", stage);
    if (stage === "cloud" || stage === "goals") {
      params.delete("devGoal");
      params.delete("devMode");
    }
    if (goal) {
      params.set("devGoal", goal);
      params.delete("devMode");
      set(target$, noTarget);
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
    case "goals": {
      return get(start$) === "cloud" ? "cloud" : null;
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
    case "sessions": {
      return "device";
    }
    case "prompt": {
      return goal === "phone" ? "sessions" : "device";
    }
    case "apps": {
      return "mcp";
    }
  }
});
export const developerBack$ = computed((get) => {
  return get(developerGuide$).stage !== "cloud";
});
export const goBackInDeveloperGuide$ = command(({ get, set }) => {
  if (get(target$).app) {
    set(chooseDeveloperApp$, null);
    return;
  }
  if (get(knownComputers$)) {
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
const installStarted$ = state(false);
export const developerInstallStarted$ = computed((get) => {
  return get(installStarted$);
});
export const startDeveloperInstall$ = command(({ set }) => {
  set(installStarted$, true);
});
const system$ = state<"mac" | "linux">("mac");
export const developerSystem$ = computed((get) => {
  return get(system$);
});
export const selectDeveloperSystem$ = command(
  ({ set }, system: "mac" | "linux") => {
    set(system$, system);
    set(installStarted$, false);
  },
);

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
const knownComputers$ = state<readonly string[] | null>(null);
export const addDeveloperComputer$ = command(
  ({ set }, rows: readonly DeveloperComputer[] | null) => {
    set(installStarted$, false);
    set(knownComputers$, rows && onlineIds(rows));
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

export const selectDeveloperComputer$ = command(
  ({ set }, computer: Pick<DeveloperComputer, "id" | "name">) => {
    set(knownComputers$, null);
    set(target$, {
      ...noTarget,
      computer: { id: computer.id, name: computer.name },
    });
  },
);

export const continueWithDeveloperComputer$ = command(
  ({ get, set }, computer: DeveloperComputer) => {
    const { goal, self } = get(developerGuide$);
    set(selectDeveloperComputer$, computer);
    if (goal === "phone") {
      set(navigateDeveloperGuide$, { stage: "sessions" });
    } else if (!self) {
      set(navigateDeveloperGuide$, { stage: "prompt" });
    }
  },
);

/** The chosen computer, or the only one that can be opened right now. */
export const selectedDeveloperComputer$ = computed(async (get) => {
  const { computer } = get(target$);
  const phone = get(developerGuide$).goal === "phone";
  const ready = (await get(developerComputers$)).filter((row) => {
    return (
      row.online === true &&
      (!phone ||
        (row.connection.supportsAgent && row.connection.supportsTerminal))
    );
  });
  return (
    ready.find((row) => {
      return row.id === computer?.id;
    }) ?? (ready.length === 1 ? ready[0] : undefined)
  );
});

const developerHost$ = computed(async (get) => {
  const { computer } = get(target$);
  const row = (await get(developerComputers$)).find((item) => {
    return item.id === computer?.id;
  });
  return row?.connection.id;
});

/** Live sessions on the chosen computer, from the App's own agent catalog. */
export const developerSessions$ = computed(async (get) => {
  const hosts = get(catalogComputers$);
  const id = await get(developerHost$);
  const host = hosts.find((item) => {
    return item.id === id;
  });
  if (!host) {
    return { status: "subscribing" as const, rows: [] };
  }
  return typeof host.reading === "string"
    ? { status: host.reading, rows: [] }
    : { status: "ready" as const, rows: catalogRows(host) };
});

export const retryDeveloperSessions$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { status } = await get(developerSessions$);
    signal.throwIfAborted();
    const id = await get(developerHost$);
    signal.throwIfAborted();
    if (id) {
      await set(retryCatalog$, id, status === "verify", signal);
    }
  },
);

// Ask for a folder instead of assuming the home folder.
export const sessionSetup = createAgentPanel(
  "setup",
  computed(() => {
    return "";
  }),
);

const typedName$ = state("");
export const typedSessionName$ = computed((get) => {
  return get(typedName$);
});
export const typeSessionName$ = command(({ set }, name: string) => {
  set(typedName$, name);
});
/** The folder names the session unless the member types another name. */
export const newSessionName$ = computed((get) => {
  const typed = get(typedName$).trim();
  const taken = get(sessionSetup.view$).sessions.some((session) => {
    return session.name === typed;
  });
  const valid =
    /^(?!t\d+$)[a-z][\w-]{0,31}$/u.test(typed) && !/[A-Z]/u.test(typed);
  return {
    name: typed || get(sessionSetup.defaultName$),
    error: !typed || (valid && !taken) ? null : taken ? "taken" : "format",
  } as const;
});

/** A session started here is chosen as soon as the computer lists it. */
export const selectedDeveloperSession$ = computed(async (get) => {
  const { session } = get(target$);
  const started = get(sessionSetup.view$).name;
  const { rows } = await get(developerSessions$);
  return rows.find((row) => {
    return started ? row.name === started : row.instanceId === session?.id;
  });
});

export const selectDeveloperSession$ = command(
  ({ get, set }, row: AgentSession) => {
    set(sessionSetup.clearSelection$);
    set(sessionSetup.close$);
    set(target$, {
      ...get(target$),
      session: {
        id: row.instanceId,
        name: row.name,
        folder: row.folderLabel,
        agent: row.agent,
      },
    });
  },
);

export const continueWithDeveloperSession$ = command(
  ({ get, set }, row: AgentSession) => {
    set(selectDeveloperSession$, row);
    if (!get(developerGuide$).self) {
      set(navigateDeveloperGuide$, { stage: "prompt" });
    }
  },
);

const creatingSession$ = state(false);
export const creatingDeveloperSession$ = computed((get) => {
  return get(creatingSession$) && get(sessionSetup.view$).phase !== "ready";
});
export const createDeveloperSession$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const connectionId = await get(developerHost$);
    signal.throwIfAborted();
    if (connectionId) {
      set(sessionSetup.clearSelection$);
      set(typedName$, "");
      set(creatingSession$, true);
      set(sessionSetup.reconnect$, connectionId, signal);
    }
  },
);
export const closeDeveloperSessionSetup$ = command(({ set }) => {
  set(creatingSession$, false);
  set(sessionSetup.close$);
  set(sessionSetup.clearSelection$);
});

export const chooseDeveloperApp$ = command(
  ({ set }, app: DeveloperApp | null) => {
    set(task$, null);
    set(copied$, false);
    set(target$, { ...noTarget, app });
  },
);

const task$ = state<string | null>(null);
export const selectedTask$ = computed((get) => {
  return get(task$);
});
// Continue waits for the prompt on screen, so a new task starts over.
const copied$ = state(false);
export const promptCopied$ = computed((get) => {
  return get(copied$);
});
export const selectTask$ = command(({ set }, value: string) => {
  set(task$, value);
  set(copied$, false);
});
export const markPromptCopied$ = command(({ set }) => {
  set(copied$, true);
});

/** The panel Home opens beside the new chat, or none for an app task. */
export const developerPanel$ = computed(async (get) => {
  const { goal } = get(developerGuide$);
  const { session } = get(target$);
  const connectionId = await get(developerHost$);
  if (goal === "apps" || !connectionId) {
    return null;
  }
  const params = new URLSearchParams({
    pnl_type: "node",
    pnl_connectionId: connectionId,
  });
  if (goal === "phone" && session) {
    params.set("pnl_tool", "agent");
    params.set("pnl_agentRef", session.id);
  }
  return params;
});

export const enterDeveloperGuide$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { hasOrg } = await get(onboardingStatus$);
    signal.throwIfAborted();
    const free = !hasOrg || (await get(isFreeBillingPlan$));
    signal.throwIfAborted();
    set(start$, free ? "cloud" : "goals");
    set(task$, null);
    set(copied$, false);
    set(addDeveloperComputer$, null);
    set(closeDeveloperSessionSetup$);
    const { stage } = get(developerGuide$);
    if (stage === "device" || stage === "sessions") {
      set(subscribeRemoteDeviceStatus$, signal);
    }
  },
);
