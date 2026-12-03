import { command } from "ccstate";
import { requestActivitySummary$ } from "./chat-activity-summary.service";
import {
  iosLiveActivitiesFollowing$,
  pushIosLiveActivityProgress$,
} from "./ios-live-activities.service";

/**
 * A heartbeat from a run a Live Activity follows refreshes what the run is
 * doing now, as an open chat's progress polling would, and pushes it.
 */
export const refreshIosLiveActivityProgress$ = command(
  async (
    { set },
    run: {
      readonly runId: string;
      readonly threadId: string;
      readonly userId: string;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const activities = await set(iosLiveActivitiesFollowing$, run, signal);
    if (activities.length === 0) {
      return;
    }
    await set(requestActivitySummary$, run, signal);
    signal.throwIfAborted();
    await set(pushIosLiveActivityProgress$, activities, signal);
  },
);
