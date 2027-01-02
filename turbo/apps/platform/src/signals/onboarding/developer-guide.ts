import { command, computed, state } from "ccstate";
import { delay } from "signal-timers";
import { detach, Reason } from "../utils.ts";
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
import {
  catalogComputers$,
  catalogRows,
  refreshLocalAgents$,
  verifyCatalog$,
} from "../agent-catalog.ts";
import { agentLauncher } from "../agent-launcher.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { isFreeBillingPlan$ } from "../okou-page/billing.ts";
import { personalAccountGroups } from "../okou-page/personal-accounts.ts";
import { openPersonalSignIn$ } from "../okou-page/subscription-linking.ts";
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

const guidePresence = createDevicePresenceScope();
// An unreachable presence service must not hold the list back for good.
const presenceWaitMs = 5000;
const presenceOverdue$ = state(false);
const limitPresenceWait$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    set(presenceOverdue$, false);
    await delay(presenceWaitMs, { signal });
    signal.throwIfAborted();
    set(presenceOverdue$, true);
  },
);
export const developerPresenceSettled$ = computed((get) => {
  return get(guidePresence.settled$) || get(presenceOverdue$);
});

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
type DeveloperGoal = "remote" | "phone" | "apps";
export type DeveloperStage =
  "cloud" | "goals" | "who" | "mcp" | "device" | "sessions" | "prompt" | "apps";

// Free members see the cloud computer first. Everyone else starts with a task.
const start$ = state<"cloud" | "goals">("goals");

interface DeveloperTarget {
  readonly computer: { readonly id: string; readonly name: string } | null;
  readonly session: {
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

/**
 * Counts from the role question. Until a task is chosen the longest path
 * stands in, so the bar only ever moves forward.
 */
export const developerProgress$ = computed((get) => {
  const { stage, goal, self } = get(developerGuide$);
  // Opening an agent yourself needs no MCP connection and no prompt.
  const path: Readonly<Record<DeveloperGoal, readonly DeveloperStage[]>> = {
    remote: self ? ["who", "device"] : ["who", "mcp", "device", "prompt"],
    phone: self
      ? ["who", "device", "sessions"]
      : ["who", "mcp", "device", "sessions", "prompt"],
    apps: ["mcp", "apps", "prompt"],
  };
  const steps: readonly DeveloperStage[] = [
    ...(get(start$) === "cloud" || stage === "cloud"
      ? (["cloud"] as const)
      : []),
    "goals",
    ...path[goal ?? "phone"],
  ];
  // An app's prompt stays on the app stage, so the URL never names it.
  const current = stage === "apps" && get(target$).app ? "prompt" : stage;
  return { current: steps.indexOf(current) + 2, total: steps.length + 1 };
});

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

/** Live sessions on the chosen computer, from the App's own agent catalog. */
export const developerSessions$ = computed((get) => {
  const { computer } = get(target$);
  const host = get(catalogComputers$).find((item) => {
    return item.id === computer?.id;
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
    const { computer } = get(target$);
    if (computer && get(developerSessions$).status === "verify") {
      await set(verifyCatalog$, computer.id, signal);
    } else {
      set(refreshLocalAgents$);
    }
  },
);

const startedSession$ = state<string | null>(null);
const startedInGuide$ = command(({ set }, name: string) => {
  set(startedSession$, name);
});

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
  const taken = get(agentLauncher.view$).sessions.some((session) => {
    return session.name === typed;
  });
  const valid =
    /^(?!t[1-9][0-9bcdfghjkmnpqrstvwxyz]*$)[a-z][a-z0-9_-]{0,31}$/u.test(typed);
  return {
    name: typed || get(agentLauncher.defaultName$),
    error: !typed || (valid && !taken) ? null : taken ? "taken" : "format",
  } as const;
});

/** A session started here is chosen as soon as the computer lists it. */
export const selectedDeveloperSession$ = computed((get) => {
  const name = get(startedSession$) ?? get(target$).session?.name;
  return get(developerSessions$).rows.find((row) => {
    return row.name === name;
  });
});

export const selectDeveloperSession$ = command(
  ({ get, set }, row: AgentSession) => {
    set(startedSession$, null);
    set(target$, {
      ...get(target$),
      session: {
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

export const createDeveloperSession$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const { computer } = get(target$);
    if (computer) {
      set(typedName$, "");
      set(agentLauncher.show$, true);
      set(
        agentLauncher.pick$,
        { ...computer, opened$: startedInGuide$ },
        signal,
      );
    }
  },
);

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
export const developerPanel$ = computed((get) => {
  const { goal } = get(developerGuide$);
  const { computer, session } = get(target$);
  if (goal === "apps" || !computer) {
    return null;
  }
  const device = { type: "node", deviceId: computer.id } as const;
  return panelParams(
    goal === "phone" && session
      ? { ...device, tool: "agent", agentSession: session.name }
      : device,
  );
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
    set(startedSession$, null);
    // Home shows the same dialog, so it must not stay open after this page.
    set(agentLauncher.show$, false);
    signal.addEventListener("abort", () => {
      set(agentLauncher.show$, false);
    });
    const { stage } = get(developerGuide$);
    if (stage === "device" || stage === "sessions") {
      set(guidePresence.start$, signal);
      detach(set(limitPresenceWait$, signal), Reason.Daemon, "presence wait");
    }
  },
);
