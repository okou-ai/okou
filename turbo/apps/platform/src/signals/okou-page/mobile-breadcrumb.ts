import { computersEnabled$ } from "../computers.ts";
import { peopleCampaignEnabled$ } from "../campaigns/people-campaign-enabled.ts";
import { computed } from "ccstate";
import type { RoutePath } from "../route-paths";
import { isWorkflowDetailRouteKey, ROUTES } from "../route-paths.ts";
import { pathParams$ } from "../route.ts";
import { activeRoute$ } from "../active-route.ts";
import { currentWorkflowDetail$ } from "../workflows-page/workflows-signals.ts";
import { i18n } from "../../i18n/index.ts";
import { locale$ } from "../locale.ts";
import { assistantName$ } from "../branding.ts";

interface MobileBreadcrumb {
  section: string;
  sectionPath?: RoutePath;
  name?: string;
}

type Params = Record<string, unknown> | null;

const CHAT_PATH = "/" as RoutePath;

const workflowsBreadcrumb$ = computed(
  async (get): Promise<MobileBreadcrumb> => {
    get(locale$);
    const section = i18n.t(($) => {
      return $.appShell.sidebar.navigation.workflows;
    });
    const params = get(pathParams$) as Params;
    const workflowId =
      params && "workflowId" in params ? String(params.workflowId) : null;
    if (workflowId) {
      const detail = await get(currentWorkflowDetail$);
      if (detail) {
        return {
          section,
          sectionPath: ROUTES.workflows,
          name: detail.displayName ?? detail.name,
        };
      }
    }
    return {
      section,
      sectionPath: ROUTES.workflows,
    };
  },
);

const chatBreadcrumb$ = computed((get): MobileBreadcrumb => {
  return {
    section: get(assistantName$),
    sectionPath: CHAT_PATH,
  };
});

/**
 * Provides breadcrumb data for the MobileTopBar.
 * For chat: resolves the active agent name and avatar.
 * For activity/team detail pages: derives a sub-page name from signals.
 * For other sections: returns a static label so the top bar has context on mobile
 * (page-level breadcrumbs use `hidden md:flex` and are invisible on mobile).
 */
export const mobileBreadcrumb$ = computed(
  async (get): Promise<MobileBreadcrumb | null> => {
    get(locale$);
    const route = get(activeRoute$);

    if (route === "computers" && !(await get(computersEnabled$))) {
      return null;
    }

    if (route === "campaigns" && !(await get(peopleCampaignEnabled$))) {
      return null;
    }

    if (route === "workflows" || isWorkflowDetailRouteKey(route)) {
      return await get(workflowsBreadcrumb$);
    }

    if (route === "works") {
      return {
        section: i18n.t(
          ($) => {
            return $.appShell.sidebar.navigation.works;
          },
          { assistantName: get(assistantName$) },
        ),
        sectionPath: ROUTES.works,
      };
    }

    // Static labels for other non-chat sections
    const nonChatSections: Partial<
      Record<string, { label: string; path: RoutePath }>
    > = {
      forYou: {
        label: i18n.t(($) => {
          return $.chat.agentSuggestions.forYou.title;
        }),
        path: ROUTES.forYou,
      },
      settings: {
        label: i18n.t(($) => {
          return $.appShell.sidebar.navigation.settings;
        }),
        path: ROUTES.settings,
      },
      computers: {
        label: i18n.t(($) => {
          return $.computers.title;
        }),
        path: ROUTES.computers,
      },
      connectors: {
        label: i18n.t(($) => {
          return $.appShell.sidebar.navigation.connectors;
        }),
        path: ROUTES.connectors,
      },
      artifacts: {
        label: i18n.t(($) => {
          return $.appShell.sidebar.navigation.artifacts;
        }),
        path: ROUTES.artifacts,
      },
      campaigns: {
        label: i18n.t(($) => {
          return $.appShell.sidebar.navigation.campaigns;
        }),
        path: ROUTES.campaigns,
      },
    };
    if (route) {
      const nonChatSection = nonChatSections[route];
      if (nonChatSection) {
        return {
          section: nonChatSection.label,
          sectionPath: nonChatSection.path,
        };
      }
    }

    // Chat-related routes
    if (route !== "home" && route !== "chat") {
      return null;
    }

    return await get(chatBreadcrumb$);
  },
);
