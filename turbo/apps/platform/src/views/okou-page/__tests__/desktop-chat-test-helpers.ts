import { vi } from "vitest";
import type { DesktopMenu } from "../../../lib/desktop-menu.ts";
import type {
  DesktopComputer,
  DesktopComputerBridge,
} from "../../../lib/desktop-chat.ts";
export function desktop(
  computer?: DesktopComputerBridge,
  contextMenu?: DesktopMenu,
  connector?: NonNullable<Window["okouDesktop"]>["connector"],
) {
  const checks = new Set<() => Promise<boolean>>();
  const visibility = new Set<(shown: boolean) => void>();
  let visible = true;
  const bridge = {
    ...(computer ? { computer } : {}),
    ...(contextMenu ? { contextMenu } : {}),
    ...(connector ? { connector } : {}),
    verify: vi.fn<NonNullable<Window["okouDesktop"]>["verify"]>(() => {
      return Promise.resolve(true);
    }),
    failed: vi.fn<() => void>(),
    manageAccount: vi.fn<NonNullable<Window["okouDesktop"]>["manageAccount"]>(),
    onWindowVisibilityChange: (listener) => {
      visibility.add(listener);
      listener(visible);
      return () => {
        visibility.delete(listener);
      };
    },
    onRefreshCheck: (check: () => Promise<boolean>) => {
      checks.add(check);
      return () => {
        checks.delete(check);
      };
    },
  } satisfies NonNullable<Window["okouDesktop"]>;
  vi.stubGlobal("okouDesktop", bridge);
  return {
    ...bridge,
    setWindowVisible(shown: boolean) {
      visible = shown;
      for (const listener of visibility) {
        listener(shown);
      }
    },
    canRefresh() {
      const [check] = checks;
      if (checks.size !== 1 || !check) {
        throw new Error("Expected a single mounted composer");
      }
      return check();
    },
  };
}

export function macComputer(
  initial: Partial<DesktopComputer> = {},
  firstSnapshot: "immediate" | "manual" = "immediate",
) {
  const mac: DesktopComputer = {
    name: "Local Mac",
    version: "1.2.3",
    status: "offline",
    permissionsReady: false,
    chromeAvailable: true,
    chromeProfiles: 0,
    computersAvailable: true,
    canCheckForUpdates: true,
    busy: false,
    ...initial,
  };
  const open = vi.fn<DesktopComputerBridge["open"]>();
  const applySetting = vi.fn<
    NonNullable<DesktopComputerBridge["applySetting"]>
  >(() => {
    return true;
  });
  const listeners = new Set<(state: DesktopComputer) => void>();
  const menus = new Set<() => void>();
  let pendingSettings = false;
  desktop({
    open,
    ...(mac.supportsInWindowSettings ? { applySetting } : {}),
    subscribe: (change, _thread, settings) => {
      menus.add(settings);
      listeners.add(change);
      if (firstSnapshot === "immediate") {
        change(mac);
      }
      if (pendingSettings) {
        pendingSettings = false;
        settings();
      }
      return () => {
        listeners.delete(change);
        menus.delete(settings);
      };
    },
  });
  return {
    open,
    applySetting,
    showSettings() {
      pendingSettings = menus.size === 0;
      for (const show of menus) {
        show();
      }
    },
    update(fields: Partial<DesktopComputer>) {
      for (const change of listeners) {
        change({ ...mac, ...fields });
      }
    },
  };
}
