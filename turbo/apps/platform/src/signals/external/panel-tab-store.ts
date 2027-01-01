import type { PanelType } from "../panel-routes.ts";
import { createTabStore } from "./workspace-tab-store.ts";

export interface PanelTab {
  readonly id: string;
  readonly query: string;
  readonly icon: PanelType;
  readonly title: string;
}

export const { read: readPanelTabs, write: writePanelTab } =
  createTabStore<PanelTab>("okou-panel-tabs", "panel_tabs");
