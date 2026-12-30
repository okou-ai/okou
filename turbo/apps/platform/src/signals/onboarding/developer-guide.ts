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
import {
  connectorCatalogItemsForSlugs,
  withBuiltinConnectorDefaults,
} from "../external/connectors.ts";

export const developerTasksEnabled$ = computed(async (get) => {
  if (window.okouDesktop) {
    return false;
  }
  const switches = await get(featureSwitches$);
  return (
    switches[FeatureSwitchKey.DeveloperOnboarding] &&
    switches[FeatureSwitchKey.DeveloperTaskOnboarding]
  );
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

export const developerComputers$ = computed(async (get) => {
  const devices = await get(remoteDeviceDirectory$);
  return devices.flatMap((device) => {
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
});

export const clientCommands = {
  codex: "codex mcp add okou --url https://okou.ai/mcp",
  claude: "claude mcp add --transport http okou https://okou.ai/mcp",
  cursor: '{"mcpServers":{"okou":{"url":"https://okou.ai/mcp"}}}',
} as const;
export type DeveloperClient = keyof typeof clientCommands;
type DeveloperGoal = "remote" | "phone" | "apps";

// Only navigation choices go in the URL. Re-read devices and accounts on
// entry. No client choice, copy action or URL proves a successful connection.
export const developerGuide$ = computed((get) => {
  const params = get(searchParams$);
  const task = params.get("devGoal");
  const goal =
    task === "remote" || task === "phone" || task === "apps" ? task : null;
  const tool = params.get("devTool");
  const client: DeveloperClient =
    tool === "claude" || tool === "cursor" ? tool : "codex";
  const step = !goal
    ? "goal"
    : goal === "phone"
      ? "computer"
      : params.get("devStage") !== "target"
        ? "client"
        : goal === "apps"
          ? "apps"
          : "computer";
  return { goal, client, step } as const;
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
    params.delete("devGoal");
    params.delete("devStage");
    params.delete("devTool");
    set(detachedNavigateTo$, ROUTES.onboarding, { searchParams: params });
  },
);

export const navigateDeveloperGuide$ = command(
  ({ get, set }, goal: DeveloperGoal | null, target = false) => {
    const params = new URLSearchParams(get(searchParams$));
    params.set("flow", "developer");
    if (goal) {
      params.set("devGoal", goal);
    } else {
      params.delete("devGoal");
      params.delete("devTool");
    }
    if (target) {
      params.set("devStage", "target");
    } else {
      params.delete("devStage");
    }
    set(detachedNavigateTo$, ROUTES.onboardingExperience, {
      searchParams: params,
    });
  },
);

type Target =
  | { kind: "computer"; id: string }
  | { kind: "app"; slug: DeveloperApp }
  | { kind: "demo"; name: "Studio Mac" | "MacBook Pro" | "Build server" };
const target$ = state<Target | null>(null);
const task$ = state("primary");
export const selectedTask$ = computed((get) => {
  return get(task$);
});
export const selectTask$ = command(({ set }, value: string) => {
  set(task$, value);
});
const preview$ = state(false);
export const showingTaskPreview$ = computed((get) => {
  return get(preview$);
});
export const showTaskPreview$ = command(({ set }, visible: boolean) => {
  set(preview$, visible);
});

export const developerTarget$ = computed((get) => {
  return get(target$);
});
export const chooseDeveloperTarget$ = command(
  ({ set }, choice: Target | null) => {
    set(task$, "primary");
    set(preview$, false);
    set(target$, choice);
  },
);

export const enterDeveloperGuide$ = command(
  ({ get, set }, signal: AbortSignal) => {
    set(chooseDeveloperTarget$, null);
    if (get(developerGuide$).step === "computer") {
      set(subscribeRemoteDeviceStatus$, signal);
    }
  },
);

export const finishDeveloperGuide$ = command(({ set }) => {
  set(detachedNavigateTo$, ROUTES.onboarding, {
    searchParams: new URLSearchParams({
      flow: "developer",
      skipOnboarding: "true",
      devStage: "finish",
    }),
    replace: true,
  });
});
