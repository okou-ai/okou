import {
  workflowDetailRoutes,
  workflowDetailTab,
  type WorkflowDetailTab,
} from "./workflow-detail-route.ts";
import { workspaceModeEnabled$ } from "../external/feature-switch.ts";
import { workflowDirectoryKeys } from "../okou-page/workspace-sidebar-mode.ts";
import {
  newGmailTrigger,
  authorizeGmail$,
  gmailEnableTarget$,
  closeGmailEnable$,
  selectGmailEnable$,
  type GmailSelection,
} from "./gmail-trigger.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";
import { GMAIL_LABEL_NOT_FOUND_ERROR_CODE } from "@okouai/api-contracts/validators/workflows";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
  workflowAutomationsContract,
} from "@okouai/api-contracts/client/workflows";
import type {
  GmailTriggerQuery,
  GoogleCalendarAutomationEventConfig,
  GithubPullRequestAction,
  WorkflowDetailResponse,
  WorkflowWebhookSecretResponse,
  WorkflowSummary,
  WorkflowAutomationsListEntry,
  WorkflowAutomationCreateRequest,
  WorkflowAutomationSummary,
  WorkflowUpdateRequest,
  WorkflowAutomationUpdateRequest,
} from "@okouai/api-contracts/contracts/workflows";

import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { activeRoute$ } from "../active-route.ts";
import { locale$ } from "../locale.ts";
import {
  detachedNavigateTo$,
  panelSearchParams$,
  pathParams$,
  replacePathSilently$,
  replaceSearchParams$,
  searchParams$,
  sidebarSearchParams$,
  sidebarSection$,
  updateSidebarSearchParams$,
} from "../route.ts";
import { isWorkflowDetailRouteKey, ROUTES } from "../route-paths.ts";
import { ensureDraft$ } from "../chat-page/create-chat-thread.ts";
import {
  reloadWorkflowData$,
  workflowReloadVersion$,
} from "./workflow-reload.ts";
import { detach, onRef, Reason } from "../utils.ts";
import {
  prepareRecentWorkflowIds$,
  recordRecentWorkflowUse$,
} from "../okou-page/recent-workflows.ts";
import {
  openSettingsBillingPlansDialog$,
  settingsActiveSection$,
} from "../okou-page/settings/settings-dialog.ts";
import { settingsDialogSessionActive$ } from "../okou-page/settings/settings-dialog-session.ts";
import {
  setSettingsSkillsQuery$,
  settingsSkillsQuery$,
} from "../okou-page/settings/settings-skills-query.ts";

type WorkflowDetailActionDialog = "copy" | "delete" | null;
export type WorkflowFilter = "all" | "private" | "public";
export type WorkflowAutomationFilter = "all" | "automated" | "without";
export type WorkflowSortMode = "next-run" | "alphabetical" | "created";

type GmailTextField = "from" | "subject" | "body" | "to" | "cc";
export type GmailTextOperator = "contains" | "containsAny" | "doesNotContain";
export type GmailMatchField = GmailTextField | "threadId";
export type GmailMatchOperator = GmailTextOperator | "is";
export interface GmailMatchCondition {
  readonly field: GmailMatchField;
  readonly operator: GmailMatchOperator;
  readonly value: string;
}

function defaultGmailMatchConditions(): readonly GmailMatchCondition[] {
  return [{ field: "from", operator: "contains", value: "" }];
}

// These forms keep independent pending submissions across close and reopen.
export const WORKFLOW_CREATION_FORMS = [
  "chat-run-finished",
  "interval",
  "scheduled",
  "once",
  "gmail-new-message",
  "gmail-label-applied",
  "github-pull-request",
  "github-workflow-job-completed",
  "github-pull-request-review-submitted",
  "github-deployment-status-created",
  "github-issue-comment-created",
  "github-workflow-run-completed",
  "google-calendar-event-created",
  "google-calendar-event-updated",
  "google-calendar-event-cancelled",
  "google-forms-response-submitted",
  "google-meet-transcript-generated",
  "notion-child-page-created",
  "notion-database-item-created",
  "notion-page-content-updated",
] as const;

export type WorkflowAutomationCreateDialog =
  (typeof WORKFLOW_CREATION_FORMS)[number] | "webhook" | null;

export type NotionPageContentUpdatedScopeMode = "page" | "database";
type WorkflowAutomationCategoryKey =
  | "schedule"
  | "email"
  | "calendar"
  | "forms"
  | "notion"
  | "github"
  | "integrations";
type WorkflowWebhookAutomationSummary = Extract<
  WorkflowAutomationSummary,
  { readonly kind: "event"; readonly eventType: "webhook-received" }
>;
export type GoogleCalendarWorkflowAutomationSummary = Extract<
  WorkflowAutomationSummary,
  {
    readonly kind: "event";
    readonly eventType:
      | "google-calendar-event-created"
      | "google-calendar-event-updated"
      | "google-calendar-event-cancelled";
  }
>;
export type WorkflowAutomationEntry = WorkflowAutomationsListEntry;
const WORKFLOW_DETAIL_FILE_PARAM = "file";
const WORKFLOW_AUTOMATION_TARGET_PARAM = "automationId";

export function isGoogleCalendarWorkflowAutomation(
  automation: WorkflowAutomationSummary,
): automation is GoogleCalendarWorkflowAutomationSummary {
  return (
    automation.kind === "event" &&
    (automation.eventType === "google-calendar-event-created" ||
      automation.eventType === "google-calendar-event-updated" ||
      automation.eventType === "google-calendar-event-cancelled")
  );
}

export type WorkflowCronFrequency =
  "every_day" | "every_weekday" | "every_week" | "every_month" | "custom";

export interface WorkflowCronFields {
  readonly frequency: WorkflowCronFrequency;
  readonly hour: number;
  readonly minute: number;
  readonly dayOfWeek: string;
  readonly dayOfMonth: string;
  readonly customCronExpression: string;
}

export function defaultWorkflowCronFields(): WorkflowCronFields {
  return {
    frequency: "every_day",
    hour: 9,
    minute: 0,
    dayOfWeek: "1",
    dayOfMonth: "1",
    customCronExpression: "0 9 * * *",
  };
}

interface WorkflowDetailFileDraft {
  readonly workflowId: string;
  readonly filePath: string | null;
  readonly sourceContent: string;
  readonly content: string;
}

interface WorkflowMetadataPatch {
  readonly workflowId: string;
  readonly displayName?: string;
  readonly name?: string;
  readonly description?: string;
}

export const workflowPanelId$ = computed((get) => {
  const params = get(panelSearchParams$);
  return get(workspaceModeEnabled$) && params.get("pnl_type") === "skill"
    ? params.get("pnl_workflowId")
    : null;
});
export const currentWorkflowId$ = computed((get): string | null => {
  const panel = get(workflowPanelId$);
  if (panel) {
    return panel;
  }
  const route = get(activeRoute$);
  if (!isWorkflowDetailRouteKey(route)) {
    return null;
  }
  const workflowId = get(pathParams$)?.workflowId;
  return typeof workflowId === "string" ? workflowId : null;
});

const internalWorkflowActionDialog$ = state<WorkflowDetailActionDialog>(null);
const internalWorkflowDemoteConfirmOpen$ = state<boolean>(false);
const fileDrafts$ = state<readonly WorkflowDetailFileDraft[]>([]);
const internalWorkflowFileEditorRevision$ = state(0);
export interface WorkflowAutomationFormDraft {
  readonly githubPullRequestAction: GithubPullRequestAction;
  readonly gmailMatchConditions: readonly GmailMatchCondition[];
  readonly scheduleCronFields: WorkflowCronFields;
  readonly notionPageContentUpdatedScope: NotionPageContentUpdatedScopeMode;
}

function defaultWorkflowAutomationFormDraft(): WorkflowAutomationFormDraft {
  return {
    githubPullRequestAction: "closed",
    gmailMatchConditions: defaultGmailMatchConditions(),
    scheduleCronFields: defaultWorkflowCronFields(),
    notionPageContentUpdatedScope: "page",
  };
}

const internalWorkflowAutomationEditor$ = state<{
  readonly automation: WorkflowAutomationSummary;
} | null>(null);
const internalWorkflowMetadataPatch$ = state<WorkflowMetadataPatch | null>(
  null,
);
const internalWorkflowAutomationCreateDialog$ = state<{
  readonly kind: Exclude<WorkflowAutomationCreateDialog, null>;
} | null>(null);
const internalCreatedWorkflowWebhookAutomation$ =
  state<WorkflowWebhookAutomationSummary | null>(null);
const internalWorkflowAutomationPickerOpen$ = state(false);
const internalWorkflowRecapStepsExpanded$ = state(false);
type WorkflowWebhookUpgradeDialogSource =
  | { readonly action: "create"; readonly workflowId: string }
  | { readonly action: "enable"; readonly automationId: string }
  | { readonly action: "menu" };
const internalWorkflowWebhookUpgradeDialogSource$ =
  state<WorkflowWebhookUpgradeDialogSource | null>(null);
const internalWorkflowAutomationPickerCategory$ =
  state<WorkflowAutomationCategoryKey>("schedule");
const internalRevealWebhookSecretAutomationId$ = state<string | null>(null);
const internalAutomationFormDraft$ = state<WorkflowAutomationFormDraft>(
  defaultWorkflowAutomationFormDraft(),
);
export const workflowActionDialog$ = computed((get) => {
  return get(internalWorkflowActionDialog$);
});

export const workflowDemoteConfirmOpen$ = computed((get) => {
  return get(internalWorkflowDemoteConfirmOpen$);
});

export const setWorkflowDemoteConfirmOpen$ = command(
  ({ set }, open: boolean) => {
    set(internalWorkflowDemoteConfirmOpen$, open);
  },
);

const pageDirectoryKeys = {
  q: "q",
  filter: "filter",
  automation: "automation",
  sort: "sort",
} as const;

// The legacy page, the sidebar and Settings share list behavior. Only the
// query owner changes, so editing a workflow filter never replaces a chat's
// query. Settings covers the other two while it shows the list.
const directoryQuery$ = computed((get) => {
  if (
    get(settingsDialogSessionActive$) &&
    get(settingsActiveSection$) === "skills"
  ) {
    return {
      params: get(settingsSkillsQuery$),
      keys: pageDirectoryKeys,
      replace$: setSettingsSkillsQuery$,
    };
  }
  if (get(sidebarSection$) === "workflows") {
    return {
      params: get(sidebarSearchParams$),
      keys: workflowDirectoryKeys,
      replace$: updateSidebarSearchParams$,
    };
  }
  return {
    params: get(searchParams$),
    keys: pageDirectoryKeys,
    replace$: replaceSearchParams$,
  };
});

function readSearchParam<T extends string>(
  value: string | null,
  allowed: readonly T[],
  fallback: T,
): T {
  return (
    allowed.find((item) => {
      return item === value;
    }) ?? fallback
  );
}

export const workflowFilter$ = computed((get): WorkflowFilter => {
  const { params, keys } = get(directoryQuery$);
  return readSearchParam(
    params.get(keys.filter),
    ["all", "private", "public"],
    "all",
  );
});

export const workflowAutomationFilter$ = computed(
  (get): WorkflowAutomationFilter => {
    const { params, keys } = get(directoryQuery$);
    return readSearchParam(
      params.get(keys.automation),
      ["all", "automated", "without"],
      readSearchParam(params.get(keys.filter), ["automated", "without"], "all"),
    );
  },
);

export const workflowSortMode$ = computed((get): WorkflowSortMode => {
  const { params, keys } = get(directoryQuery$);
  return readSearchParam(
    params.get(keys.sort),
    ["next-run", "alphabetical", "created"],
    "created",
  );
});

export const workflowSearchQuery$ = computed((get) => {
  const { params, keys } = get(directoryQuery$);
  return params.get(keys.q) ?? "";
});

const updateDirectoryQuery$ = command(
  (
    { get, set },
    updates: Partial<Record<keyof typeof workflowDirectoryKeys, string>>,
  ) => {
    const { params, keys, replace$ } = get(directoryQuery$);
    const next = new URLSearchParams(params);
    const defaults = {
      filter: "all",
      automation: "all",
      q: "",
      sort: "created",
    };
    for (const key of ["filter", "automation", "q", "sort"] as const) {
      const value = updates[key];
      if (value === undefined) {
        continue;
      }
      if (value === defaults[key]) {
        next.delete(keys[key]);
      } else {
        next.set(keys[key], value);
      }
    }
    set(replace$, next);
  },
);

export const setWorkflowFilter$ = command(
  ({ get, set }, filter: WorkflowFilter) => {
    set(updateDirectoryQuery$, {
      filter,
      automation: get(workflowAutomationFilter$),
    });
  },
);

export const setWorkflowAutomationFilter$ = command(
  ({ get, set }, automation: WorkflowAutomationFilter) => {
    set(updateDirectoryQuery$, { filter: get(workflowFilter$), automation });
  },
);

export const clearWorkflowFilters$ = command(({ set }) => {
  set(updateDirectoryQuery$, { filter: "all", automation: "all" });
});

export const setWorkflowSortMode$ = command(
  ({ set }, sort: WorkflowSortMode) => {
    set(updateDirectoryQuery$, { sort });
  },
);

export const setWorkflowSearchQuery$ = command(({ set }, search: string) => {
  set(updateDirectoryQuery$, { q: search });
});

export const setWorkflowActionDialog$ = command(
  ({ set }, dialog: WorkflowDetailActionDialog) => {
    set(internalWorkflowActionDialog$, dialog);
  },
);

export const workflowFileDraft$ = computed((get) => {
  const workflowId = get(currentWorkflowId$);
  const path = get(selectedWorkflowFilePath$);
  return get(fileDrafts$).find((draft) => {
    return draft.workflowId === workflowId && draft.filePath === path;
  });
});

export const setWorkflowFileDraft$ = command(
  ({ set }, draft: WorkflowDetailFileDraft) => {
    set(fileDrafts$, (current) => {
      const others = current.filter((entry) => {
        return (
          entry.workflowId !== draft.workflowId ||
          entry.filePath !== draft.filePath
        );
      });
      return draft.content === draft.sourceContent
        ? others
        : [...others, draft];
    });
  },
);

export const clearWorkflowFileDraft$ = command(
  ({ set }, workflowId: string, filePath: string | null) => {
    set(fileDrafts$, (current) => {
      return current.filter((draft) => {
        return draft.workflowId !== workflowId || draft.filePath !== filePath;
      });
    });
  },
);

export const workflowFileEditorRevision$ = computed((get) => {
  return get(internalWorkflowFileEditorRevision$);
});

export const discardWorkflowFileDraft$ = command(({ get, set }) => {
  const draft = get(workflowFileDraft$);
  if (draft) {
    set(clearWorkflowFileDraft$, draft.workflowId, draft.filePath);
  }
  set(internalWorkflowFileEditorRevision$, (revision) => {
    return revision + 1;
  });
});

export const workflowMetadataPatch$ = computed((get) => {
  return get(internalWorkflowMetadataPatch$);
});

export const patchWorkflowMetadataForm$ = command(
  (
    { set },
    input: {
      readonly workflowId: string;
      readonly patch: Omit<WorkflowMetadataPatch, "workflowId">;
    },
  ) => {
    set(internalWorkflowMetadataPatch$, (patch) => {
      if (!patch || patch.workflowId !== input.workflowId) {
        return { workflowId: input.workflowId, ...input.patch };
      }
      return { ...patch, ...input.patch };
    });
  },
);

export const resetWorkflowMetadataForm$ = command(({ set }) => {
  set(internalWorkflowMetadataPatch$, null);
});

export const resetWorkflowDetailUiState$ = command(({ set }) => {
  set(closeGmailEnable$, "detail");
  set(internalWorkflowDemoteConfirmOpen$, false);
  set(internalWorkflowAutomationPickerOpen$, false);
  set(internalWorkflowAutomationPickerCategory$, "schedule");
  set(internalWorkflowWebhookUpgradeDialogSource$, null);
  set(internalRevealWebhookSecretAutomationId$, null);
  set(internalWorkflowActionDialog$, null);
  set(fileDrafts$, []);
  set(internalWorkflowFileEditorRevision$, 0);
  set(internalWorkflowAutomationEditor$, null);
  set(internalWorkflowMetadataPatch$, null);
  set(internalWorkflowAutomationCreateDialog$, null);
  set(internalCreatedWorkflowWebhookAutomation$, null);
  set(internalAutomationFormDraft$, defaultWorkflowAutomationFormDraft());
  set(internalWorkflowRecapStepsExpanded$, false);
});

export const workflowRecapStepsExpanded$ = computed((get) => {
  return get(internalWorkflowRecapStepsExpanded$);
});

export const setWorkflowRecapStepsExpanded$ = command(
  ({ set }, expanded: boolean) => {
    set(internalWorkflowRecapStepsExpanded$, expanded);
  },
);

export const workflowDetailActiveTab$ = computed((get) => {
  if (get(workflowPanelId$)) {
    return workflowDetailTab(get(panelSearchParams$).get("pnl_tab"));
  }
  const route = get(activeRoute$);
  return workflowDetailTab(route ? ROUTES[route] : null);
});

export const setWorkflowDetailActiveTab$ = command(
  ({ get, set }, tab: WorkflowDetailTab) => {
    const workflowId = get(currentWorkflowId$);
    if (!workflowId) {
      return;
    }
    set(replacePathSilently$, workflowDetailRoutes[tab], { workflowId });
  },
);

export const editingWorkflowAutomation$ = computed((get) => {
  return get(internalWorkflowAutomationEditor$)?.automation ?? null;
});

export const setEditingWorkflowAutomation$ = command(
  (
    { set },
    automation: WorkflowAutomationSummary | null,
    draft?: Partial<WorkflowAutomationFormDraft>,
  ) => {
    if (automation) {
      set(internalAutomationFormDraft$, {
        ...defaultWorkflowAutomationFormDraft(),
        ...draft,
      });
    }
    set(
      internalWorkflowAutomationEditor$,
      automation === null ? null : { automation },
    );
  },
);

export const workflowAutomationCreateDialog$ = computed((get) => {
  return get(internalWorkflowAutomationCreateDialog$)?.kind ?? null;
});
export const createdWorkflowWebhookAutomation$ = computed((get) => {
  return get(internalCreatedWorkflowWebhookAutomation$);
});

export const revealWebhookSecretAutomationId$ = computed((get) => {
  return get(internalRevealWebhookSecretAutomationId$);
});

export const setRevealWebhookSecretAutomationId$ = command(
  ({ set }, automationId: string | null) => {
    set(internalRevealWebhookSecretAutomationId$, automationId);
  },
);

export const setWorkflowAutomationCreateDialog$ = command(
  ({ get, set }, dialog: WorkflowAutomationCreateDialog) => {
    if (
      dialog !== "webhook" &&
      get(internalCreatedWorkflowWebhookAutomation$) !== null
    ) {
      set(reloadWorkflows$);
    }
    if (dialog === "gmail-new-message" || dialog === "gmail-label-applied") {
      set(newGmailTrigger.open$);
    }
    set(
      internalWorkflowAutomationCreateDialog$,
      dialog === null ? null : { kind: dialog },
    );
    if (dialog !== "webhook") {
      set(internalCreatedWorkflowWebhookAutomation$, null);
    }
    if (dialog !== null) {
      set(internalAutomationFormDraft$, defaultWorkflowAutomationFormDraft());
    }
  },
);

export const workflowAutomationPickerOpen$ = computed((get) => {
  return get(internalWorkflowAutomationPickerOpen$);
});

export const setWorkflowAutomationPickerOpen$ = command(
  ({ set }, open: boolean) => {
    set(internalWorkflowAutomationPickerOpen$, open);
    // Reset to the first category each time the picker opens.
    if (open) {
      set(internalWorkflowAutomationPickerCategory$, "schedule");
    }
  },
);

export const workflowWebhookUpgradeDialogOpen$ = computed((get) => {
  return get(internalWorkflowWebhookUpgradeDialogSource$) !== null;
});

export const workflowWebhookUpgradeDialogSource$ = computed((get) => {
  return get(internalWorkflowWebhookUpgradeDialogSource$);
});

export const setWorkflowWebhookUpgradeDialogOpen$ = command(
  ({ set }, open: boolean) => {
    set(
      internalWorkflowWebhookUpgradeDialogSource$,
      open ? { action: "menu" } : null,
    );
  },
);

export const chooseWorkflowAutomation$ = command(
  (
    { set },
    kind: Exclude<WorkflowAutomationCreateDialog, null>,
    webhookTierEligible: boolean,
  ) => {
    set(setWorkflowAutomationPickerOpen$, false);
    if (kind === "webhook" && !webhookTierEligible) {
      set(setWorkflowWebhookUpgradeDialogOpen$, true);
      return;
    }
    set(setWorkflowAutomationCreateDialog$, kind);
  },
);

export const upgradeForWorkflowWebhooks$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    set(internalWorkflowWebhookUpgradeDialogSource$, null);
    await set(openSettingsBillingPlansDialog$, "workflow_webhook", signal);
  },
);

export const workflowAutomationPickerCategory$ = computed((get) => {
  return get(internalWorkflowAutomationPickerCategory$);
});

export const setWorkflowAutomationPickerCategory$ = command(
  ({ set }, category: WorkflowAutomationCategoryKey) => {
    set(internalWorkflowAutomationPickerCategory$, category);
  },
);

export const automationFormDraft$ = computed((get) => {
  return get(internalAutomationFormDraft$);
});

export const patchAutomationFormDraft$ = command(
  ({ set }, patch: Partial<WorkflowAutomationFormDraft>) => {
    set(internalAutomationFormDraft$, (current) => {
      return { ...current, ...patch };
    });
  },
);

/** The supplementary file selected in the detail viewer, or null. */
export const selectedWorkflowFilePath$ = computed((get) => {
  return get(workflowPanelId$)
    ? get(panelSearchParams$).get("pnl_file")
    : get(searchParams$).get(WORKFLOW_DETAIL_FILE_PARAM);
});

const internalWorkflowFileInput$ = state<HTMLInputElement | null>(null);

export const setWorkflowFileInput$ = onRef(
  command(({ set }, element: HTMLInputElement, signal: AbortSignal) => {
    set(internalWorkflowFileInput$, element);
    signal.addEventListener("abort", () => {
      set(internalWorkflowFileInput$, null);
    });
  }),
);

export const showWorkflowFilePicker$ = command(({ get }) => {
  get(internalWorkflowFileInput$)?.showPicker();
});

export const targetedWorkflowAutomationId$ = computed((get) => {
  return get(workflowPanelId$)
    ? get(panelSearchParams$).get("pnl_automationId")
    : get(searchParams$).get(WORKFLOW_AUTOMATION_TARGET_PARAM);
});

export const scrollTargetedWorkflowAutomationIntoViewRef$ = onRef(
  command((_context, element: HTMLElement, signal: AbortSignal) => {
    signal.throwIfAborted();
    element.scrollIntoView({ block: "center" });
    // Deep-link navigation hands keyboard focus to the selected automation,
    // rather than leaving it on the notification dialog that just unmounted.
    element.focus({ preventScroll: true });
  }),
);

export const setSelectedWorkflowFilePath$ = command(
  ({ get, set }, path: string | null) => {
    const workflowId = get(currentWorkflowId$);
    if (!workflowId) {
      return;
    }
    const params = new URLSearchParams();
    if (path) {
      params.set(WORKFLOW_DETAIL_FILE_PARAM, path);
    }
    set(
      replacePathSilently$,
      ROUTES.workflowDetailInstructions,
      { workflowId },
      params,
    );
  },
);

/** Bump to refetch every workflow list and detail. */
export const reloadWorkflows$ = command(({ set }) => {
  set(reloadWorkflowData$);
});

// A directory retry should leave a successful sibling list and open detail alone.
const workflowsRetry$ = state(0);
const automationsRetry$ = state(0);
export const retryWorkflowDirectory$ = command(
  ({ set }, failed: { workflows: boolean; automations: boolean }) => {
    if (failed.workflows) {
      set(workflowsRetry$, (version) => {
        return version + 1;
      });
    }
    if (failed.automations) {
      set(automationsRetry$, (version) => {
        return version + 1;
      });
    }
  },
);

export const allVisibleWorkflows$ = computed(
  async (get): Promise<readonly WorkflowSummary[]> => {
    get(workflowsRetry$);
    get(workflowReloadVersion$);
    const locale = get(locale$);
    const client = get(apiClient$)(workflowsCollectionContract);

    const result = await accept(client.list({ query: {} }), [200]);
    return [...result.body].sort((a, b) => {
      if (a.visibility !== b.visibility) {
        return a.visibility === "public" ? -1 : 1;
      }
      const aTitle = a.displayName ?? a.name;
      const bTitle = b.displayName ?? b.name;
      return aTitle.localeCompare(bTitle, locale);
    });
  },
);

export const allWorkflowAutomationEntries$ = computed(
  async (get): Promise<readonly WorkflowAutomationEntry[]> => {
    get(automationsRetry$);
    get(workflowReloadVersion$);
    const locale = get(locale$);

    const automationClient = get(apiClient$)(workflowAutomationsContract);
    const automationResult = await accept(
      automationClient.listWorkspace(),
      [200],
    );
    return [...automationResult.body].sort((a, b) => {
      if (a.automation.enabled !== b.automation.enabled) {
        return a.automation.enabled ? -1 : 1;
      }
      const aNext = a.automation.nextRunAt ?? "";
      const bNext = b.automation.nextRunAt ?? "";
      if (aNext && bNext && aNext !== bNext) {
        return aNext.localeCompare(bNext);
      }
      if (aNext !== bNext) {
        return aNext ? -1 : 1;
      }
      const aTitle = a.workflow.displayName ?? a.workflow.name;
      const bTitle = b.workflow.displayName ?? b.workflow.name;
      return aTitle.localeCompare(bTitle, locale);
    });
  },
);

async function readWorkflowDetail(
  createClient: ApiClientFactory,
  workflowId: string,
): Promise<WorkflowDetailResponse | null> {
  const result = await accept(
    createClient(workflowsDetailContract).get({
      params: { workflowId },
    }),
    [200, 403, 404],
    undefined,
    { showErrorToast: false },
  );
  return result.status === 200 ? result.body : null;
}

/** The workflow detail derived from the active route. */
export const currentWorkflowDetail$ = computed(
  (get): Promise<WorkflowDetailResponse | null> => {
    get(workflowReloadVersion$);
    const workflowId = get(currentWorkflowId$);
    if (!workflowId) {
      return Promise.resolve(null);
    }
    return readWorkflowDetail(get(apiClient$), workflowId);
  },
);

export const updateWorkflow$ = command(
  async (
    { get, set },
    input: { workflowId: string; body: WorkflowUpdateRequest },
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(workflowsDetailContract);
    await accept(
      client.update({
        params: { workflowId: input.workflowId },
        body: input.body,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(reloadWorkflows$);
  },
);

export const saveWorkflowMetadata$ = command(
  async (
    { get, set },
    input: { workflowId: string; body: WorkflowUpdateRequest },
    signal: AbortSignal,
  ) => {
    const patch = get(internalWorkflowMetadataPatch$);
    await set(updateWorkflow$, input, signal);
    signal.throwIfAborted();
    if (get(internalWorkflowMetadataPatch$) === patch) {
      set(resetWorkflowMetadataForm$);
    }
  },
);

export const deleteWorkflow$ = command(
  async ({ get, set }, workflowId: string, signal: AbortSignal) => {
    const client = get(apiClient$)(workflowsDetailContract);
    await accept(
      client.delete({
        params: { workflowId },
        fetchOptions: { signal },
      }),
      [204],
    );
    signal.throwIfAborted();
    set(reloadWorkflows$);
  },
);

export const openWorkflowChat$ = command(
  async ({ get, set }, workflowId: string, signal: AbortSignal) => {
    const client = get(apiClient$)(workflowsDetailContract);
    const result = await accept(
      client.chatThread({
        params: { workflowId },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    const draft = set(ensureDraft$, result.body.chatThreadId);
    set(draft.clear$);
    set(draft.setInput$, result.body.prompt);
    set(detachedNavigateTo$, ROUTES.chat, {
      pathParams: { threadId: result.body.chatThreadId },
    });
  },
);

export type WorkflowAutomationFormRequest = Exclude<
  WorkflowAutomationCreateRequest,
  { eventType: "webhook-received" }
>;

export const createWorkflowAutomation$ = command(
  async (
    { get, set },
    workflowId: string,
    body: WorkflowAutomationFormRequest,
    selection: GmailSelection | undefined,
    signal: AbortSignal,
  ) => {
    const dialog = get(internalWorkflowAutomationCreateDialog$);
    const client = get(apiClient$)(workflowAutomationsContract);
    const eventType = body.kind === "event" ? body.eventType : undefined;
    const query = selection
      ? await set(authorizeGmail$, selection, signal)
      : undefined;
    signal.throwIfAborted();
    if (
      query === null ||
      (selection && get(internalWorkflowAutomationCreateDialog$) !== dialog)
    ) {
      return;
    }
    const gmailLabel = eventType === "gmail-label-applied";
    const googleForms = eventType === "google-forms-response-submitted";
    const result = await accept(
      client.create({
        params: { workflowId },
        query,
        body,
        fetchOptions: { signal },
      }),
      [201],
      gmailLabel || googleForms ? signal : undefined,
      gmailLabel
        ? {
            expectedErrors: { 400: [GMAIL_LABEL_NOT_FOUND_ERROR_CODE] },
            showExpectedErrorToast: false,
          }
        : undefined,
    );
    signal.throwIfAborted();
    let warning: string | undefined;
    if (googleForms) {
      if (
        result.body.kind !== "event" ||
        result.body.eventType !== "google-forms-response-submitted"
      ) {
        throw new Error("Expected Google Forms workflow automation summary");
      }
      warning = result.body.warning;
    }
    set(reloadWorkflows$);
    if (dialog && get(internalWorkflowAutomationCreateDialog$) === dialog) {
      set(setWorkflowAutomationCreateDialog$, null);
    }
    if (warning) {
      toast.warning(warning);
    }
  },
);

export const createWorkflowWebhookAutomation$ = command(
  async (
    { get, set },
    input: { readonly workflowId: string },
    signal: AbortSignal,
  ): Promise<WorkflowWebhookAutomationSummary | null> => {
    const dialog = get(internalWorkflowAutomationCreateDialog$);
    const client = get(apiClient$)(workflowAutomationsContract);
    const result = await accept(
      client.create({
        params: { workflowId: input.workflowId },
        body: {
          kind: "event",
          eventType: "webhook-received",
          eventConfig: {
            provider: "webhook",
            event: "received",
            auth: { mode: "hmac-sha256" },
          },
        },
        fetchOptions: { signal },
      }),
      [201, 402],
    );
    signal.throwIfAborted();
    if (result.status === 402) {
      if (result.body.error.code === "TEAM_REQUIRED") {
        if (
          !dialog ||
          get(internalWorkflowAutomationCreateDialog$) !== dialog
        ) {
          return null;
        }
        set(internalWorkflowWebhookUpgradeDialogSource$, {
          action: "create",
          workflowId: input.workflowId,
        });
        return null;
      }
      throw new Error(result.body.error.message);
    }
    if (
      result.body.kind !== "event" ||
      result.body.eventType !== "webhook-received"
    ) {
      throw new Error("Expected webhook workflow automation summary");
    }
    if (dialog && get(internalWorkflowAutomationCreateDialog$) === dialog) {
      set(internalCreatedWorkflowWebhookAutomation$, result.body);
    } else {
      set(reloadWorkflows$);
    }
    return result.body;
  },
);

export const revealWorkflowWebhookSecret$ = command(
  async (
    { get },
    input: { readonly automationId: string },
    signal: AbortSignal,
  ): Promise<WorkflowWebhookSecretResponse> => {
    const client = get(apiClient$)(workflowAutomationsContract);
    const result = await accept(
      client.revealWebhookSecret({
        params: { id: input.automationId },
        body: undefined,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return result.body;
  },
);

const GOOGLE_CALENDAR_EVENT_BY_TYPE: Readonly<
  Record<
    GoogleCalendarWorkflowAutomationSummary["eventType"],
    GoogleCalendarAutomationEventConfig["event"]
  >
> = {
  "google-calendar-event-created": "event_created",
  "google-calendar-event-updated": "event_updated",
  "google-calendar-event-cancelled": "event_cancelled",
};

export const saveWorkflowAutomation$ = command(
  async (
    { get, set },
    input: { readonly automationId: string } & WorkflowAutomationUpdateRequest,
    signal: AbortSignal,
  ): Promise<void> => {
    const editor = get(internalWorkflowAutomationEditor$);
    const { automationId, ...body } = input;
    const client = get(apiClient$)(workflowAutomationsContract);
    const isGmailLabel =
      "eventConfig" in body &&
      body.eventConfig.provider === "gmail" &&
      body.eventConfig.event === "label_applied";
    await accept(
      client.update({
        params: { id: automationId },
        body,
        fetchOptions: { signal },
      }),
      [200],
      signal,
      isGmailLabel
        ? {
            expectedErrors: { 400: [GMAIL_LABEL_NOT_FOUND_ERROR_CODE] },
            showExpectedErrorToast: false,
          }
        : undefined,
    );
    signal.throwIfAborted();
    set(reloadWorkflows$);
    if (
      "eventConfig" in body &&
      body.eventConfig.provider === "google-calendar"
    ) {
      const detail = await get(currentWorkflowDetail$);
      signal.throwIfAborted();
      const automation = detail?.automations.find((candidate) => {
        return candidate.id === automationId;
      });
      if (
        !automation ||
        !isGoogleCalendarWorkflowAutomation(automation) ||
        GOOGLE_CALENDAR_EVENT_BY_TYPE[automation.eventType] !==
          body.eventConfig.event ||
        automation.warning !== undefined
      ) {
        throw new Error("Google Calendar automation recovery did not complete");
      }
    }
    if (editor && get(internalWorkflowAutomationEditor$) === editor) {
      set(setEditingWorkflowAutomation$, null);
    }
  },
);

interface AutomationChange {
  automationId: string;
  enabled: boolean;
  selection?: GmailSelection;
}

const changing$ = state<ReadonlySet<string>>(new Set());
export const changingAutomations$ = computed((get) => {
  return get(changing$);
});

const writeAutomation$ = command(
  async (
    { get },
    input: AutomationChange,
    query: GmailTriggerQuery | undefined,
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(workflowAutomationsContract);
    const request = input.enabled
      ? client.enable({
          params: { id: input.automationId },
          query,
          fetchOptions: { signal },
        })
      : client.disable({
          params: { id: input.automationId },
          fetchOptions: { signal },
        });
    return await accept(request, [200, 402], signal);
  },
);

// The same automation can be visible in the directory and detail at once.
export const setWorkflowAutomationEnabled$ = command(
  async ({ get, set }, input: AutomationChange, signal: AbortSignal) => {
    const target = input.selection ? get(gmailEnableTarget$) : null;
    if (input.selection && target?.automationId !== input.automationId) {
      return;
    }
    const query = input.selection
      ? await set(authorizeGmail$, input.selection, signal)
      : undefined;
    signal.throwIfAborted();
    if (query === null || (target && get(gmailEnableTarget$) !== target)) {
      return;
    }
    // Authorizing a mailbox can outlive a dismissed confirmation. Only
    // lock other surfaces once the current confirmation starts the write.
    const id = input.automationId;
    if (get(changing$).has(id)) {
      return;
    }
    set(changing$, (ids) => {
      return new Set(ids).add(id);
    });
    const result = await set(writeAutomation$, input, query, signal).finally(
      () => {
        set(changing$, (ids) => {
          const remaining = new Set(ids);
          remaining.delete(id);
          return remaining;
        });
      },
    );
    signal.throwIfAborted();
    if (result.status === 402) {
      if (result.body.error.code === "TEAM_REQUIRED") {
        set(internalWorkflowWebhookUpgradeDialogSource$, {
          action: "enable",
          automationId: input.automationId,
        });
        return;
      }
      throw new Error(result.body.error.message);
    }
    if (target && get(gmailEnableTarget$) === target) {
      set(selectGmailEnable$, null);
    }
    set(reloadWorkflows$);
  },
);

export const runWorkflowAutomationNow$ = command(
  async (
    { get, set },
    automationId: string,
    recencySignal: AbortSignal,
    signal: AbortSignal,
  ): Promise<{ chatThreadId: string; runId: string | null }> => {
    const workflowId = get(currentWorkflowId$);
    const workflowUse = workflowId
      ? set(prepareRecentWorkflowIds$, [workflowId], signal)
      : null;
    signal.throwIfAborted();
    const client = get(apiClient$)(workflowAutomationsContract);
    const result = await accept(
      client.run({
        params: { id: automationId },
        fetchOptions: { signal },
      }),
      [201],
    );
    signal.throwIfAborted();
    if (workflowUse) {
      detach(
        set(recordRecentWorkflowUse$, workflowUse, recencySignal),
        Reason.Daemon,
        "accepted automation workflow recency",
      );
    }
    return result.body;
  },
);

export const deleteWorkflowAutomation$ = command(
  async ({ get, set }, automationId: string, signal: AbortSignal) => {
    const client = get(apiClient$)(workflowAutomationsContract);
    await accept(
      client.delete({ params: { id: automationId }, fetchOptions: { signal } }),
      [204],
    );
    signal.throwIfAborted();
    set(reloadWorkflows$);
  },
);

/** Resolve conflicts to the existing private record; never overwrite a copy. */
export const makePrivateWorkflowCopy$ = command(
  async (
    { get, set },
    workflow: WorkflowDetailResponse,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const collection = get(apiClient$)(workflowsCollectionContract);
    const detail = get(apiClient$)(workflowsDetailContract);
    const findCopy = async () => {
      const result = await accept(
        collection.list({ query: {}, fetchOptions: { signal } }),
        [200],
      );
      return result.body.find((item) => {
        return item.name === workflow.name && item.visibility === "private";
      });
    };
    let copy = await findCopy();
    signal.throwIfAborted();
    if (!copy) {
      const result = await accept(
        detail.copy({
          params: { workflowId: workflow.id },
          body: {},
          fetchOptions: { signal },
        }),
        [201, 409],
      );
      signal.throwIfAborted();
      if (result.status === 201) {
        copy = result.body;
      } else {
        copy = await findCopy();
        if (!copy) {
          return await accept(Promise.resolve(result), [201], signal);
        }
      }
    }
    signal.throwIfAborted();
    set(reloadWorkflows$);
    set(setWorkflowActionDialog$, null);
    set(detachedNavigateTo$, ROUTES.workflowDetailInstructions, {
      pathParams: { workflowId: copy.id },
    });
  },
);
