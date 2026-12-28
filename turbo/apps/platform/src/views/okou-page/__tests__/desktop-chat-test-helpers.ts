import { vi } from "vitest";
import type { DesktopMenu } from "../../../lib/desktop-menu.ts";
import type {
  DesktopComputer,
  DesktopComputerBridge,
} from "../../../lib/desktop-chat.ts";
export function desktop(
  computer?: DesktopComputerBridge,
  contextMenu?: DesktopMenu,
) {
  const checks = new Set<() => Promise<boolean>>();
  const bridge = {
    ...(computer ? { computer } : {}),
    ...(contextMenu ? { contextMenu } : {}),
    verify: vi.fn<NonNullable<Window["okouDesktop"]>["verify"]>(() => {
      return Promise.resolve(true);
    }),
    failed: vi.fn<() => void>(),
    manageAccount: vi.fn<() => void>(),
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
    canRefresh() {
      const [check] = checks;
      if (checks.size !== 1 || !check) {
        throw new Error("Expected a single mounted composer");
      }
      return check();
    },
  };
}

export function macComputer(initial: Partial<DesktopComputer> = {}) {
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
  const listeners = new Set<(state: DesktopComputer) => void>();
  desktop({
    open,
    subscribe: (change) => {
      listeners.add(change);
      change(mac);
      return () => {
        listeners.delete(change);
      };
    },
  });
  return {
    open,
    update(fields: Partial<DesktopComputer>) {
      for (const change of listeners) {
        change({ ...mac, ...fields });
      }
    },
  };
}
