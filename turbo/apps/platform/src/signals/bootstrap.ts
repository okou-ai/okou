import { nodePanel } from "./remote-node.ts";
import { setupDesktopComputer$ } from "./desktop-computer.ts";
import { setupAttachmentNavigation$ } from "./attachment-navigation.ts";
import { setupEmailConnectPage$ } from "./okou-page/email-connect-page.ts";
import {
  setFriendReferralOpen$,
  captureFriendReferral$,
  registerFriendReferral$,
} from "./friend-referrals.ts";
import { closeComputerCapacityDialog$ } from "./queue-page/queue-panel-state.ts";
import { resetGetStartedMenu$ } from "./okou-page/get-started.ts";
import { resetConnectorAccountDialogs$ } from "./okou-page/settings/connector-account-dialogs.ts";
import { closeSidebarSubscriptionUsage$ } from "./okou-page/sidebar-subscription-entry.ts";
import { activeRoute$ } from "./active-route.ts";
import { resetProjectUi$ } from "./projects/project-ui.ts";
import { command, computed, state, type Command } from "ccstate";
import { createElement } from "react";
import { setupClerkUser$, watchOrgSwitch$ } from "./auth.ts";
import {
  setupAuthenticatedRealtime$,
  setupAuthenticatedBootstrapData$,
} from "./authenticated-daemons.ts";
import { initTheme$, syncThemePreferences$ } from "./theme.ts";
import { initializeUserPreferences$ } from "./okou-page/settings/user-preferences.ts";
import { initLocale$, syncLocalePreference$ } from "./locale.ts";
import { recordLastVisitedChatPage$ } from "./okou-page/nav.ts";
import {
  revealHomeDirectory$,
  setupWorkspaceSidebar$,
} from "./okou-page/workspace-directory.ts";
import { setupComposerWorkflows$ } from "./okou-page/composer-workflows.ts";
import { setupChatThreadIndicators$ } from "./chat-page/chat-thread-indicators.ts";
import { setupAcquisitionEvents$ } from "./acquisition/events.ts";
import { setRootSignal$ } from "./root-signal.ts";
import { setupChatDatabase$ } from "./chat-database/signals.ts";
import {
  captureArtifactReferral$,
  createRouter,
  initRoutes$,
  detachedNavigateTo$,
  setupPageWrapper,
  setupAuthPageWrapper,
  pathParams$,
  pathname$,
  type RouterPathParams,
} from "./route.ts";
import { registerServiceWorker$ } from "../lib/push-notifications.ts";
import { onDomEventFn, resetSignal } from "./utils.ts";
import { setupVisualViewportKeyboardState } from "../lib/visual-viewport-keyboard.ts";
import { refreshChatListLayout$ } from "./chat-page/chat-list-layout.ts";
import "./pwa-install.ts";
import { ROUTES } from "./route-paths.ts";

import { setupGlobalMethod$ } from "./bootstrap/global-method.ts";
import { setupLoggers$ } from "./bootstrap/loggers.ts";
import { setupSlackConnectPage$ } from "./okou-page/slack-connect-page.ts";
import { setupWechatConnectPage$ } from "./okou-page/wechat-connect-page.ts";
import { setupDiscordConnectPage$ } from "./okou-page/discord-connect-page.ts";
import { setupAgentPhoneConnectPage$ } from "./okou-page/agentphone-connect-page.ts";
import {
  setupGithubConnectPage$,
  setupGithubSettingsPage$,
} from "./okou-page/github-connect-page.ts";
import { setupTeamsConnectPage$ } from "./okou-page/teams-connect-page.ts";
import { setupTelegramConnectPage$ } from "./okou-page/telegram-connect-page.ts";
import {
  setupFeishuSettingsPage$,
  setupFeishuSetupPage$,
} from "./okou-page/feishu-settings-page.ts";
import { setupFeishuOAuthCallbackPage$ } from "./okou-page/feishu-oauth-callback-page.ts";
import { setupArtifactWindow$ } from "./artifacts-page/artifact-window.ts";
import { setupArtifactsPage$ } from "./artifacts-page/artifacts-page-setup.ts";
import { setupWorkflowsPage$ } from "./workflows-page/workflows-page-setup.ts";
import { setupWorkflowDetailPage$ } from "./workflows-page/workflow-detail-page-setup.ts";
import { setupWorksPage$ } from "./works-page/works-page-setup.ts";
import { setupHomeChatPage$ } from "./okou-page/home-chat-page-setup.ts";
import { setupProjectPage$ } from "./projects/project-page-setup.ts";
import { restoreProjectExpansion$ } from "./projects/project-expansion.ts";
import { revealCurrentThreadProject$ } from "./projects/projects.ts";
import { setupPanelHistory$ } from "./chat-page/panel-coordinator.ts";
import { setupChatPage$ } from "./chat-page/chat-page-setup.ts";
import { clearPageThread$ } from "./chat-page/chat-thread-panes.ts";
import { setupPromptPage$ } from "./prompt-page/prompt-page-setup.ts";
import {
  setupOnboardingEntryPage$,
  setupOnboardingExperiencePage$,
  setupOnboardingSourcesPage$,
  setupOnboardingReadyPage$,
  setupOnboardingSkillsPage$,
  setupOnboardingSlackPage$,
  setupOnboardingTeamPage$,
  setupOnboardingCapabilitiesPage$,
} from "./onboarding/onboarding-sources-first-page-setup.ts";
import { setupIdeationPage$ } from "./okou-page/ideation-page-setup.ts";
import {
  setupComputersPage$,
  setupConnectorsPage$,
} from "./connectors-page/connectors-page-setup.ts";
import { setupForYouPage$ } from "./okou-page/for-you-page-setup.ts";
import { setupBrowserAuthorizationPage$ } from "./browser-authorization/browser-authorization-page-setup.ts";
import { setupBrowserSessionPage$ } from "./browser-session/browser-session-page-setup.ts";
import { setupMailDraftPage$ } from "./mail-draft/mail-draft-page-setup.ts";
import { setupMailDraftBatchPage$ } from "./mail-draft/mail-draft-batch-page-setup.ts";
import { panelSession$ } from "./chat-page/panel-location.ts";
import { syncPanel$, stopPanel$ } from "./chat-page/setup-panel.ts";
import { setupSubscriptionResetPage$ } from "./subscription-reset/subscription-reset-page-setup.ts";
import { setupBrowserUserActionPage$ } from "./browser-user-action/browser-user-action-page-setup.ts";
import { setupDirectedConnectPage$ } from "./connectors-page/directed-connect-page-setup.ts";
import { setupConnectorRedirectingPage$ } from "./connectors-page/connector-redirecting-page-setup.ts";
import { captureConnectorOAuth$ } from "./connectors-page/connector-oauth-continuation.ts";
import { setupConnectorAuthorizationPage$ } from "./connectors-page/connector-authorization-page-setup.ts";
import {
  setupConnectorCallbackPage$,
  setupConnectorOAuthReturnPage$,
} from "./connectors-page/connector-callback-page-setup.ts";
import { setupBankingConnectReturnPage$ } from "./banking-connect-return-page-setup.ts";
import { setupEmailUnsubscribePage$ } from "./email-unsubscribe/email-unsubscribe-page-setup.ts";
import {
  redirectLegacySignIn$,
  setupSignInV1Page$,
  setupSignUpV1Page$,
} from "./auth-v1-page-setup.ts";
import { setupOAuthConsentPage$ } from "./oauth-consent-page-setup.ts";
import { setupHostedSiteAuthorizationPage$ } from "./hosted-site-authorization-page-setup.ts";
import { setupHostedSiteAccessPage$ } from "./hosted-site-access-page-setup.ts";
import { setupStandaloneChatApprovalPage$ } from "./standalone-chat-approval-page-setup.ts";
import { setupPermissionAllowPage$ } from "./permission-allow/permission-allow-page-setup.ts";
import { setupPermissionBatchPage$ } from "./permission-allow/permission-batch-page-setup.ts";
import { setupLabPage$ } from "./lab-page/lab-page-setup.ts";
import { setupExportPage$ } from "./export-page/export-page-setup.ts";
import { initSlackOrg$ as handleSlackRedirect$ } from "./okou-page/slack.ts";
import { setupSkeletonPage$, setupErrorPage$ } from "./skeleton-page-setup.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { updatePage$, pageLayout$ } from "./react-router.ts";
import {
  setupBillingSettingsRedirect$,
  setupLegacySettingsRedirect$,
} from "./okou-page/settings/legacy-settings-redirect.ts";
import { NotFoundPage } from "../views/not-found-page.tsx";
import { setupSharedArtifact$ } from "./shared-artifact.ts";
import { setupSharedThreadPage$ } from "./shared-thread-page/shared-thread-page-setup.ts";

import { setupThreadNumberShortcuts$ } from "./okou-page/thread-number-shortcuts.ts";
import { setupKeyboardShortcutHints$ } from "./keyboard-shortcut-hints.ts";
import { setupChatThreadFilterShortcut$ } from "./okou-page/chat-thread-filter-selection.ts";
import { setupChatThreadPinShortcuts$ } from "./chat-page/chat-thread-pin-shortcuts.ts";
import {
  setupChatListShortcut$,
  setupGlobalKeyboardShortcuts$,
} from "./okou-page/global-keyboard-shortcuts.ts";
import { setupProjectActionShortcuts$ } from "./projects/project-action-shortcuts.ts";
import { setupProjectFoldShortcuts$ } from "./projects/project-fold-shortcuts.ts";
import { setupProjectOrderShortcuts$ } from "./projects/project-order-shortcuts.ts";
import { loadFeatureSwitches$ } from "./external/feature-switch.ts";
import { bootstrapOnboardingGuard$ } from "./okou-page/onboard-guard.ts";
import {
  checkUnifiedSettingsParam$,
  openDefaultSettings$,
} from "./okou-page/settings/settings-dialog.ts";
import { captureInvitationRedirect$ } from "./invitation-redirect.ts";
import { captureDiscordApprovalFragment$ } from "./okou-page/discord-oauth-approval.ts";
import {
  mobileChatViewport$,
  setupPwaNavigation$,
} from "./okou-page/pwa-navigation.ts";
import { setupPwaMePage$ } from "./okou-page/pwa-me-page-setup.ts";
import {
  initBootstrapPhaseTiming$,
  markBootstrapLocaleInitCompleted$,
  markBootstrapLocaleInitStarted$,
} from "../lib/posthog.ts";

const setupNotFoundPage$ = command(async ({ set }, signal: AbortSignal) => {
  set(updatePage$, createElement(NotFoundPage));
  await set(hideAppSkeleton$, signal);
});

const redirectLegacyChat$ = command(({ get, set }) => {
  const params = get(pathParams$) ?? {};
  set(detachedNavigateTo$, ROUTES.chat, {
    pathParams: { threadId: String(params.id) } as RouterPathParams,
    replace: true,
  });
});

function setupSettingsParamAfterStableRoute(
  setupPage: Command<Promise<void> | void, [AbortSignal]>,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    set(resetProjectUi$);
    // A direct link may resolve the panel before the page has any content.
    const layout = get(pageLayout$);
    if (get(panelSession$) && layout !== "sidebar" && layout !== "chat") {
      set(updatePage$, null, "sidebar");
    }
    const initialPathname = get(pathname$);
    const restoreExpansion = get(activeRoute$) !== "project";
    // Sidebar expansion state must restore before revealing the active chat's
    // Project, without re-fetching Projects on route setup.
    await Promise.all([
      set(setupPage, signal),
      restoreExpansion ? set(restoreProjectExpansion$, signal) : undefined,
    ]);
    signal.throwIfAborted();
    if (get(pathname$) !== initialPathname) {
      return;
    }
    set(revealCurrentThreadProject$);
    await set(checkUnifiedSettingsParam$, signal);
  });
}

function setupAuthSidebarPageWrapper(
  setupPage: Command<Promise<void> | void, [AbortSignal]>,
) {
  return setupAuthPageWrapper(setupSettingsParamAfterStableRoute(setupPage));
}

const setupAuthenticatedPwaMePage$ =
  setupAuthSidebarPageWrapper(setupPwaMePage$);

const setupPwaMeRoute$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(mobileChatViewport$)) {
    set(stopPanel$);
  }
  await set(
    get(mobileChatViewport$)
      ? setupAuthenticatedPwaMePage$
      : setupNotFoundPage$,
    signal,
  );
});

const workspacePanelRoute = {
  setupSidebar$: setupWorkspaceSidebar$,
  syncPanel$,
  stopPanel$,
  recordLocation$: recordLastVisitedChatPage$,
} as const;
const ROUTE_CONFIG = [
  {
    path: ROUTES.artifactWindow,
    setup: setupAuthPageWrapper(setupArtifactWindow$),
    analytics: false,
  },
  {
    path: ROUTES.attachmentDownload,
    setup: setupAuthPageWrapper(setupAttachmentNavigation$),
    analytics: false,
  },
  {
    path: ROUTES.sharedArtifact,
    setup: setupPageWrapper(setupSharedArtifact$),
    analytics: false,
  },
  {
    // Retained share links have no TTL; #32492 owns their compatibility drain.
    path: ROUTES.legacySharedArtifact,
    setup: setupPageWrapper(setupSharedArtifact$),
    analytics: false,
  },
  {
    path: ROUTES.sharedThread,
    setup: setupSharedThreadPage$,
    analytics: false,
  },
  {
    path: ROUTES.signIn,
    setup: setupPageWrapper(setupSignInV1Page$),
  },
  {
    path: ROUTES.signInCatchAll,
    setup: setupPageWrapper(setupSignInV1Page$),
  },
  {
    path: ROUTES.signUp,
    setup: setupPageWrapper(setupSignUpV1Page$),
  },
  {
    path: ROUTES.signUpCatchAll,
    setup: setupPageWrapper(setupSignUpV1Page$),
  },
  {
    path: ROUTES.oauthConsent,
    setup: setupPageWrapper(setupOAuthConsentPage$),
  },
  {
    path: ROUTES.hostedSiteAuthorize,
    setup: setupAuthPageWrapper(setupHostedSiteAuthorizationPage$, {
      requireOrganization: false,
    }),
    analytics: false,
  },
  {
    path: ROUTES.hostedSiteAccess,
    setup: setupPageWrapper(setupHostedSiteAccessPage$),
    analytics: false,
  },

  {
    path: ROUTES.project,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupProjectPage$),
  },
  // --- New routes ---
  {
    path: ROUTES.chat,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupChatPage$),
  },
  {
    path: ROUTES.browser,
    setup: setupAuthPageWrapper(setupBrowserSessionPage$),
  },
  {
    path: ROUTES.mailDraftBatch,
    setup: setupAuthPageWrapper(setupMailDraftBatchPage$),
  },
  {
    path: ROUTES.mailDraft,
    setup: setupAuthPageWrapper(setupMailDraftPage$),
  },
  {
    path: ROUTES.subscriptionReset,
    setup: setupAuthPageWrapper(setupSubscriptionResetPage$),
  },
  {
    path: ROUTES.browserUserAction,
    setup: setupAuthPageWrapper(setupBrowserUserActionPage$),
  },
  {
    path: ROUTES.prompt,
    authenticatedSetupWithHandoff: setupPromptPage$,
  },
  {
    path: ROUTES.ideas,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupIdeationPage$),
  },
  {
    path: ROUTES.browserAuthorize,
    setup: setupAuthPageWrapper(setupBrowserAuthorizationPage$),
  },
  {
    path: ROUTES.bankingAccess,
    setup: setupAuthPageWrapper(setupStandaloneChatApprovalPage$),
  },
  {
    path: ROUTES.elicitation,
    setup: setupAuthPageWrapper(setupStandaloneChatApprovalPage$),
  },
  {
    path: ROUTES.connectorAccountMemberApproval,
    setup: setupAuthPageWrapper(setupStandaloneChatApprovalPage$),
  },
  {
    path: ROUTES.bankingConnectReturnResult,
    setup: setupBankingConnectReturnPage$,
  },
  {
    path: ROUTES.bankingConnectReturn,
    setup: setupBankingConnectReturnPage$,
  },
  {
    path: ROUTES.connectorOAuthReturn,
    setup: setupConnectorOAuthReturnPage$,
    analytics: false,
  },
  {
    path: ROUTES.connectorOAuthConfirm,
    setup: setupConnectorAuthorizationPage$,
    analytics: false,
  },
  {
    path: ROUTES.connectorCallbackResult,
    setup: setupConnectorCallbackPage$,
  },
  {
    path: ROUTES.larkOAuthCallback,
    analytics: false,
    setup: setupFeishuOAuthCallbackPage$,
  },
  {
    path: ROUTES.feishuOAuthCallback,
    analytics: false,
    setup: setupFeishuOAuthCallbackPage$,
  },
  {
    path: ROUTES.connectorCallback,
    analytics: false,
    setup: setupConnectorCallbackPage$,
  },
  {
    path: ROUTES.connectorRedirecting,
    setup: setupConnectorRedirectingPage$,
  },
  {
    path: ROUTES.emailUnsubscribe,
    setup: setupEmailUnsubscribePage$,
  },
  {
    path: ROUTES.directedAuthorize,
    setup: setupAuthPageWrapper(setupDirectedConnectPage$),
  },
  {
    path: ROUTES.directedReconnect,
    setup: setupAuthPageWrapper(setupDirectedConnectPage$),
  },
  {
    path: ROUTES.directedConnect,
    setup: setupAuthPageWrapper(setupDirectedConnectPage$),
  },
  {
    path: ROUTES.computers,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupComputersPage$),
  },
  {
    path: ROUTES.connectors,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupConnectorsPage$),
  },
  {
    path: ROUTES.forYou,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupForYouPage$),
    inPlaceSearchParams: ["suggestion"],
  },
  {
    path: ROUTES.me,
    ...workspacePanelRoute,
    setup: setupPwaMeRoute$,
  },
  {
    path: ROUTES.connectorPermissions,
    setup: setupAuthPageWrapper(setupPermissionAllowPage$),
  },
  {
    path: ROUTES.remoteBatch,
    setup: setupAuthPageWrapper(setupPermissionBatchPage$),
  },
  {
    path: ROUTES.connectorPermissionsBatch,
    setup: setupAuthPageWrapper(setupPermissionBatchPage$),
  },
  {
    path: ROUTES.workflowDetail,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorkflowDetailPage$),
  },
  {
    path: ROUTES.workflowDetailAutomations,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorkflowDetailPage$),
  },
  {
    path: ROUTES.workflowDetailVisualization,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorkflowDetailPage$),
  },
  {
    path: ROUTES.workflowDetailInstructions,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorkflowDetailPage$),
  },
  {
    path: ROUTES.workflowDetailInfo,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorkflowDetailPage$),
  },
  {
    path: ROUTES.workflows,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorkflowsPage$),
  },
  {
    path: ROUTES.artifacts,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupArtifactsPage$),
  },
  {
    path: ROUTES.settingsSlack,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupSlackConnectPage$),
  },
  {
    path: ROUTES.settingsWechat,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWechatConnectPage$),
  },
  {
    path: ROUTES.settingsDiscord,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupDiscordConnectPage$),
  },
  {
    path: ROUTES.settingsDiscordInstall,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupDiscordConnectPage$),
  },
  {
    path: ROUTES.settingsTeams,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupTeamsConnectPage$),
  },
  {
    path: ROUTES.settingsFeishu,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupFeishuSettingsPage$),
  },
  {
    path: ROUTES.settingsLark,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupFeishuSettingsPage$),
  },
  {
    path: ROUTES.settingsFeishuSetup,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupFeishuSetupPage$),
  },
  {
    path: ROUTES.settingsFeishuSetupBot,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupFeishuSetupPage$),
  },
  {
    path: ROUTES.settingsLarkSetup,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupFeishuSetupPage$),
  },
  {
    path: ROUTES.settingsLarkSetupBot,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupFeishuSetupPage$),
  },
  {
    path: ROUTES.settingsGithub,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupGithubSettingsPage$),
  },
  {
    path: ROUTES.githubConnect,
    setup: setupAuthPageWrapper(setupGithubConnectPage$),
  },
  {
    // Direct alias preserves Telegram's standalone auth and URL context.
    path: ROUTES.settingsTelegram,
    setup: setupAuthPageWrapper(setupTelegramConnectPage$),
  },
  {
    path: ROUTES.telegramConnect,
    setup: setupAuthPageWrapper(setupTelegramConnectPage$),
  },
  {
    path: ROUTES.settingsEmail,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupEmailConnectPage$),
  },
  {
    path: ROUTES.settingsAgentPhone,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupAgentPhoneConnectPage$),
  },
  {
    path: ROUTES.settingsWhatsapp,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupAgentPhoneConnectPage$),
  },
  {
    path: ROUTES.works,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupWorksPage$),
  },
  {
    path: ROUTES.settings,
    setup: setupAuthPageWrapper(setupLegacySettingsRedirect$),
  },
  {
    path: ROUTES.settingsBilling,
    setup: setupAuthPageWrapper(setupBillingSettingsRedirect$),
  },
  {
    path: ROUTES.lab,
    ...workspacePanelRoute,
    setup: setupAuthSidebarPageWrapper(setupLabPage$),
  },
  {
    path: ROUTES.exportData,
    setup: setupAuthPageWrapper(setupExportPage$),
  },
  {
    path: ROUTES.onboarding,
    authenticatedSetupWithHandoff: setupOnboardingEntryPage$,
  },
  {
    path: ROUTES.onboardingSources,
    authenticatedSetupWithHandoff: setupOnboardingSourcesPage$,
  },
  {
    path: ROUTES.onboardingTeam,
    setup: setupAuthPageWrapper(setupOnboardingTeamPage$),
  },
  {
    path: ROUTES.onboardingExperience,
    authenticatedSetupWithHandoff: setupOnboardingExperiencePage$,
  },
  {
    path: ROUTES.onboardingSkills,
    authenticatedSetupWithHandoff: setupOnboardingSkillsPage$,
  },
  {
    path: ROUTES.onboardingSlack,
    authenticatedSetupWithHandoff: setupOnboardingSlackPage$,
  },
  {
    path: ROUTES.onboardingCapabilities,
    authenticatedSetupWithHandoff: setupOnboardingCapabilitiesPage$,
  },
  {
    path: ROUTES.onboardingReady,
    authenticatedSetupWithHandoff: setupOnboardingReadyPage$,
  },
  {
    path: ROUTES.skeleton,
    setup: setupSkeletonPage$,
  },
  {
    path: ROUTES.error,
    setup: setupErrorPage$,
  },
  {
    path: ROUTES.home,
    ...workspacePanelRoute,
    onNavigate$: revealHomeDirectory$,
    setup: setupAuthPageWrapper(setupHomeChatPage$),
  },

  // --- Redirect routes (backward compatibility) ---
  {
    path: ROUTES.legacySignInToken,
    setup: redirectLegacySignIn$,
    analytics: false,
  },
  { path: "/chat/:id", setup: redirectLegacyChat$ },
  {
    path: "/preferences",
    setup: setupAuthPageWrapper(setupLegacySettingsRedirect$),
  },

  {
    // Catch-all: keep unknown paths in place and show the not-found surface.
    path: "{/*path}",
    setup: setupNotFoundPage$,
  },
] as const;

// App panels can outlive the page beneath them.
function prepareRouteSetup(
  path: string,
  workspace: boolean,
  setupPage: Command<Promise<void> | void, [AbortSignal]>,
) {
  const clearPanes = path !== ROUTES.chat;
  return command(async ({ set }, signal: AbortSignal) => {
    if (!workspace) {
      set(stopPanel$);
    } else {
      set(setupPanelHistory$, signal);
      set(setupChatListShortcut$, signal);
      set(setupProjectActionShortcuts$, signal);
      // The shell survives navigation. Only dismiss its transient controls.
      signal.addEventListener(
        "abort",
        () => {
          set(setFriendReferralOpen$, false);
          set(closeComputerCapacityDialog$);
          set(closeSidebarSubscriptionUsage$);
          set(resetConnectorAccountDialogs$);
          set(resetGetStartedMenu$);
        },
        { once: true },
      );
    }
    if (clearPanes) {
      set(clearPageThread$);
    }
    await set(setupPage, signal);
  });
}

// Build the routes once per application, before running bootstrap.
// Authentication and preparation use the page. Only an accepted handoff
// (for example the first message in a new thread) can outlive that page.
export function createPageRoutes(rootSignal: AbortSignal) {
  const routes = ROUTE_CONFIG.map((route) => {
    if ("authenticatedSetupWithHandoff" in route) {
      const setup = setupAuthPageWrapper(
        command(({ set }, pageSignal: AbortSignal) => {
          return set(
            route.authenticatedSetupWithHandoff,
            pageSignal,
            rootSignal,
          );
        }),
      );
      return {
        path: route.path,
        setup: prepareRouteSetup(route.path, false, setup),
      };
    }
    return {
      ...route,
      setup: prepareRouteSetup(route.path, "syncPanel$" in route, route.setup),
    };
  });
  return createRouter(routes, rootSignal);
}

type PageRoutes = ReturnType<typeof createPageRoutes>;

function notificationChatThreadId(data: unknown): string | null {
  if (
    typeof data !== "object" ||
    data === null ||
    !("type" in data) ||
    data.type !== "NOTIFICATION_CLICK" ||
    !("url" in data) ||
    typeof data.url !== "string" ||
    !URL.canParse(data.url, window.location.origin)
  ) {
    return null;
  }

  const url = new URL(data.url, window.location.origin);
  if (url.origin !== window.location.origin) {
    return null;
  }

  return /^\/chats\/([^/]+)$/u.exec(url.pathname)?.[1] ?? null;
}

const setupNotificationListener$ = command(({ set }, signal: AbortSignal) => {
  navigator.serviceWorker?.addEventListener(
    "message",
    onDomEventFn((event: MessageEvent<unknown>): void => {
      const threadId = notificationChatThreadId(event.data);
      if (threadId) {
        set(detachedNavigateTo$, ROUTES.chat, {
          pathParams: { threadId },
        });
      }
    }),
    {
      signal,
    },
  );
});

export type BootstrapView = "app" | "error";

// The shell mounts before route setup finishes. Observe the same operation on
// both sides of that first render without starting any of its reads again.
const initialLoad$ = state<Promise<void> | null>(null);
export const startup$ = computed((get) => {
  return get(initialLoad$);
});

export const retryStartup$ = command(() => {
  location.reload();
});

const completeBootstrap$ = command(
  async (
    { set },
    routes: PageRoutes,
    render: (view: BootstrapView) => void,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(initLocale$, signal);
    signal.throwIfAborted();
    set(markBootstrapLocaleInitCompleted$);
    set(initTheme$, signal);
    set(setupPwaNavigation$, signal);

    // The entry point must replace the startup screen even when loading
    // switches fails. Leave the rejection intact for the entrance handler.
    let view: BootstrapView = "error";
    const prepareApp = async () => {
      await set(loadFeatureSwitches$, signal);
      signal.throwIfAborted();
      set(setupAuthenticatedRealtime$, signal);
      // The first render can handle a checkout return that reads the member's locale.
      await set(initializeUserPreferences$, signal);
      signal.throwIfAborted();
      view = "app";
    };
    await prepareApp().finally(() => {
      if (!signal.aborted) {
        render(view);
      }
    });
    signal.throwIfAborted();

    set(handleSlackRedirect$);
    await set(registerFriendReferral$, signal);
    signal.throwIfAborted();

    await Promise.all([
      set(setupAuthenticatedBootstrapData$, signal),
      set(initRoutes$, routes, signal),
      set(bootstrapOnboardingGuard$, signal),
      set(setupGlobalMethod$, signal),
      set(registerServiceWorker$, signal),
      set(setupNotificationListener$, signal),

      set(setupThreadNumberShortcuts$, signal),
      set(setupKeyboardShortcutHints$, signal),
      set(setupChatThreadFilterShortcut$, signal),
      set(setupChatThreadPinShortcuts$, signal),
      set(setupGlobalKeyboardShortcuts$, signal),
      set(setupProjectFoldShortcuts$, signal),
      set(setupProjectOrderShortcuts$, signal),
      set(syncLocalePreference$, signal),
      set(syncThemePreferences$, signal),
    ]);

    signal.throwIfAborted();
  },
);

const resetViewportSettleSignal$ = resetSignal();

export const bootstrap$ = command(
  async (
    { set },
    routes: PageRoutes,
    render: (view: BootstrapView) => void,
    signal: AbortSignal,
  ): Promise<void> => {
    setupVisualViewportKeyboardState(
      signal,
      () => {
        return set(resetViewportSettleSignal$, signal);
      },
      () => {
        // The mobile tab bar hides while the keyboard is open.
        return set(refreshChatListLayout$, signal);
      },
    );
    set(captureConnectorOAuth$);
    set(captureDiscordApprovalFragment$, signal);
    set(initBootstrapPhaseTiming$);
    set(captureInvitationRedirect$);
    set(captureArtifactReferral$, signal);
    set(markBootstrapLocaleInitStarted$);
    set(setRootSignal$, signal);
    set(setupAcquisitionEvents$, signal);
    // Claims `clerkUser$` in this synchronous pass. The daemons and route
    // setups below read it, and without an owner it never settles.
    const clerkIdentitySetup = set(setupClerkUser$, signal);
    set(setupChatThreadIndicators$);
    set(
      setupDesktopComputer$,
      nodePanel.checkMacAccess$,
      openDefaultSettings$,
      signal,
    );
    set(setupComposerWorkflows$, signal);
    set(setupLoggers$);

    await set(captureFriendReferral$, signal);
    signal.throwIfAborted();

    const workspaceSwitch = set(watchOrgSwitch$, signal);
    const chatDatabaseSetup = set(setupChatDatabase$, signal);
    const ready = set(completeBootstrap$, routes, render, signal);
    set(initialLoad$, ready);

    await Promise.all([
      clerkIdentitySetup,
      workspaceSwitch,
      chatDatabaseSetup,
      ready,
    ]).finally(() => {
      // A shared read may reject after the app that awaited it has gone away.
      signal.throwIfAborted();
    });
  },
);
