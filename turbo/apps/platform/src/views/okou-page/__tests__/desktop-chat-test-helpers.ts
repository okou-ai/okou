import { vi } from "vitest";
import type { DesktopMenu } from "../../../lib/desktop-menu.ts";
import type { DesktopComputerBridge } from "../../../lib/desktop-chat.ts";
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
