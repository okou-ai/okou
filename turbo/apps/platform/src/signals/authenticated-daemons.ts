import { retireDriveReview$ } from "./chat-page/drive-review.ts";
import {
  runConnectorDirectory$,
  retireConnectorDirectory$,
} from "./connector-directory.ts";
import {
  refreshLocalAgents$,
  setupLocalAgent$,
  subscribeLocalAgents$,
} from "./agent-catalog.ts";
import { startComputers$, retireComputers$ } from "./owned-computers.ts";
import { routeSessionChanged$ } from "./route.ts";
import {
  runArtifactDirectory$,
  retireArtifactDirectory$,
} from "./artifacts-page/owned-artifacts.ts";
import { subscribeRemoteDeviceStatus$ } from "./remote-devices.ts";
import { subscribeProjectSkillsRealtime$ } from "./projects/project-skills.ts";
import { setupProjectGit$ } from "./projects/project-git-workspace.ts";
import { command } from "ccstate";
import { clerk$, clerkUser$, setupClerk$, type SessionChange } from "./auth.ts";
import {
  setupChatDatabaseRealtime$,
  startChatEventWarming$,
} from "./chat-database/realtime.ts";
import { chatDatabaseReady$ } from "./chat-database/signals.ts";
import {
  initializeChatThreadEventSource$,
  prepareChatThreadEventSource$,
} from "./chat-page/chat-thread-event-sourcing.ts";
import { refreshBuiltinTemplateCatalog$ } from "./external/builtin-template-catalog.ts";
import {
  invalidateSubscriptions$,
  invalidateUserModels$,
  setupUserModelsRealtime$,
} from "./external/user-models.ts";
import {
  invalidateBillingStatus$,
  setupBillingRealtime$,
} from "./okou-page/billing.ts";
import { subscribeAgentPhoneChanged$ } from "./okou-page/agentphone.ts";
import { subscribeCustomTemplatesChanged$ } from "./okou-page/custom-template-library.ts";
import {
  resetForYouFeedVersion$,
  subscribeForYouSources$,
} from "./okou-page/for-you-sources.ts";
import { setupGetStartedRewards$ } from "./okou-page/get-started.ts";
import { subscribeSlackChanged$ } from "./okou-page/slack.ts";
import { subscribePresentationTemplatesChanged$ } from "./okou-page/presentation-template-library.ts";
import { subscribePermissionUpdate$ } from "./permission-allow/permission-allow-signals.ts";
import {
  closeNodeTunnelsOnExit$,
  releaseSessionTunnels$,
} from "./node-tunnel-transport.ts";
import { initializeProjectEventSource$ } from "./projects/projects.ts";
import { setupServiceStatus$ } from "./instatus-status.ts";
import { setupRealtime$ } from "./realtime.ts";
import { detach, Reason, resetSignal } from "./utils.ts";

const runAppRealtimeDaemons$ = command(
  async (
    { set },
    initialization: Promise<boolean>,
    signal: AbortSignal,
  ): Promise<void> => {
    const authenticated = await initialization;
    signal.throwIfAborted();
    if (!authenticated) {
      return;
    }
    set(setupGetStartedRewards$, signal);
    set(subscribeAgentPhoneChanged$, signal);
    set(subscribeSlackChanged$, signal);
    set(subscribePermissionUpdate$, signal);
    set(setupBillingRealtime$, signal);
    set(setupUserModelsRealtime$, signal);
    set(subscribeCustomTemplatesChanged$, signal);
    set(setupProjectGit$, signal);
    set(subscribeRemoteDeviceStatus$, signal);
    set(subscribeLocalAgents$, signal);
    set(subscribeProjectSkillsRealtime$, signal);
  },
);

const resetMemberRealtime$ = resetSignal();

const onSessionChanged$ = command(({ set }, change: SessionChange) => {
  // watchOrgSwitch$ bootstraps the next member in a new document. Retire
  // this member's transport before a pending renewal can use the new session.
  if (change === "replaced") {
    set(retireComputers$);
    set(retireArtifactDirectory$);
    set(retireConnectorDirectory$);
    set(resetMemberRealtime$);
  }
  set(resetForYouFeedVersion$);
  set(invalidateUserModels$);
  set(invalidateSubscriptions$);
  set(invalidateBillingStatus$);
  set(refreshBuiltinTemplateCatalog$);
  if (change !== "initial") {
    set(retireDriveReview$);
    set(releaseSessionTunnels$);
    set(routeSessionChanged$, change === "renewed");
  }
});

const prepareMember$ = command(
  async (
    { get, set },
    root: AbortSignal,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [, user] = await Promise.all([
      set(setupClerk$, onSessionChanged$, root),
      get(clerkUser$),
    ]);
    signal.throwIfAborted();
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    return Boolean(user && clerk.organization);
  },
);

const initializeAuthenticatedRealtime$ = command(
  async ({ get, set }, member: Promise<boolean>, signal: AbortSignal) => {
    const authenticated = await member;
    signal.throwIfAborted();
    if (!authenticated) {
      return false;
    }

    set(setupLocalAgent$, signal);
    let realtimeReady = false;
    using _fallbackAgents = {
      [Symbol.dispose]() {
        if (!realtimeReady && !signal.aborted) {
          set(refreshLocalAgents$);
        }
      },
    };
    detach(
      set(startComputers$, signal),
      Reason.Daemon,
      "personal computer directory",
    );
    await get(chatDatabaseReady$);
    signal.throwIfAborted();
    await set(setupRealtime$, signal);
    signal.throwIfAborted();
    realtimeReady = true;
    set(subscribeForYouSources$, signal);
    return true;
  },
);

/** Run user-scoped application realtime services for the root lifecycle. */
export const setupAuthenticatedRealtime$ = command(
  ({ set }, root: AbortSignal): void => {
    set(prepareChatThreadEventSource$, root);
    set(closeNodeTunnelsOnExit$, root);
    const signal = set(resetMemberRealtime$, root);
    const member = set(prepareMember$, root, signal);
    const initialization = set(
      initializeAuthenticatedRealtime$,
      member,
      signal,
    );
    // Claim readiness before authentication or realtime setup settles, so
    // startup failures remain visible to consumers.
    const chatDatabaseRealtime = set(
      setupChatDatabaseRealtime$,
      initialization,
      signal,
    );
    const templates = set(
      subscribePresentationTemplatesChanged$,
      initialization,
      signal,
    );
    detach(
      (async (ownerSignal: AbortSignal): Promise<void> => {
        await Promise.all([
          chatDatabaseRealtime,
          templates,
          // Read the local directory before transport startup, but own its
          // subscription here so a failed connection is reported only once.
          set(runArtifactDirectory$, member, ownerSignal),
          set(runConnectorDirectory$, member, ownerSignal),
          set(setupServiceStatus$, initialization, ownerSignal),
          set(runAppRealtimeDaemons$, initialization, ownerSignal),
        ]);
      })(signal),
      Reason.Daemon,
      "authenticated daemons",
    );
  },
);

const initializeChatHistory$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    await set(initializeChatThreadEventSource$, signal);
    signal.throwIfAborted();
    set(startChatEventWarming$, signal);
  },
);

/** Complete finite authenticated data setup while the initial route loads. */
export const setupAuthenticatedBootstrapData$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const user = await get(clerkUser$);
    signal.throwIfAborted();
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (!user || !clerk.organization) {
      return;
    }
    await get(chatDatabaseReady$);
    signal.throwIfAborted();
    await Promise.all([
      set(initializeChatHistory$, signal),
      set(initializeProjectEventSource$, signal),
    ]);
    signal.throwIfAborted();
  },
);
