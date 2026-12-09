import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { proactiveSuggestionsContract } from "@okouai/api-contracts/contracts/proactive-suggestions";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { feedRoutes } from "../feed";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { proactiveSuggestionsRoutes } from "../proactive-preferences";
import { createBddApi } from "./helpers/api-bdd";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const brief = setupApp({ context, routes: morningBriefPreferenceRoutes })(
  morningBriefPreferenceContract,
);
const suggestions = setupApp({ context, routes: proactiveSuggestionsRoutes })(
  proactiveSuggestionsContract,
);
const feed = setupApp({ context, routes: feedRoutes })(feedContract);

test(
  "proactive-preferences-001 keeps Chat and browser delivery preferences in sync without changing unrelated sources",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    await createBddApi(context).updateUserTimezone(actor, "UTC");
    const run = await owner.sendChatRun(actor, {
      prompt: "Show the delivery controls for my proactive notices",
    });
    const execution = await owner.executionInput(run.runId);
    const token = execution.platformEnvironment.OKOU_TOKEN;
    if (!token) {
      throw new Error("Expected a credential issued to the member's Chat Run");
    }
    const headers = { authorization: `Bearer ${token}` };
    function browserHeaders() {
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      return { authorization: "Bearer clerk-session" };
    }
    const paused = {
      enabled: false,
      status: "paused",
      unavailableReason: null,
    };
    const initialBrief = await accept(brief.get({ headers }), [200]);
    const initialSuggestions = await accept(
      suggestions.get({ headers }),
      [200],
    );
    expect([initialBrief.body, initialSuggestions.body]).toStrictEqual([
      paused,
      paused,
    ]);
    for (const enabled of [true, false, true]) {
      const body = { enabled };
      const expected = {
        ...body,
        status: enabled ? "enabled" : "paused",
        unavailableReason: null,
      };
      const changedBrief = await accept(brief.update({ headers, body }), [200]);
      const changedSuggestions = await accept(
        suggestions.updateWithFeed({ headers, body }),
        [200],
      );
      expect([changedBrief.body, changedSuggestions.body]).toStrictEqual([
        expected,
        expected,
      ]);
      const readBrief = await accept(
        brief.get({ headers: browserHeaders() }),
        [200],
      );
      const readSuggestions = await accept(
        suggestions.get({ headers: browserHeaders() }),
        [200],
      );
      expect([readBrief.body, readSuggestions.body]).toStrictEqual([
        expected,
        expected,
      ]);
      const sources = await accept(
        feed.sources({ headers: browserHeaders() }),
        [200],
      );
      expect(sources.body).toStrictEqual({
        suggestions: enabled,
        whatsNew: true,
        offers: true,
        systemUpdates: true,
      });
    }
    const stopped = await accept(
      suggestions.updateWithFeed({ headers, body: { enabled: false } }),
      [200],
    );
    expect(stopped.body).toStrictEqual(paused);
    const independentlyEnabled = {
      suggestions: false,
      whatsNew: true,
      offers: true,
      systemUpdates: true,
    };
    for (const key of ["whatsNew", "offers", "systemUpdates"] as const) {
      independentlyEnabled[key] = false;
      const changed = await accept(
        feed.updateSources({ headers, body: { [key]: false } }),
        [200],
      );
      const read = await accept(
        feed.sources({ headers: browserHeaders() }),
        [200],
      );
      expect([changed.body, read.body]).toStrictEqual([
        independentlyEnabled,
        independentlyEnabled,
      ]);
    }
  },
);
