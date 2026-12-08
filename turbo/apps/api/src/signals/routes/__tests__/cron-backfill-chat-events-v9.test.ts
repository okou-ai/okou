import { cronBackfillChatEventsV9Contract } from "@okouai/api-contracts/contracts/cron";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronBackfillChatEventsV9Routes } from "../cron-backfill-chat-events-v9";
import { createBddApi } from "./helpers/api-bdd";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const bdd = createBddApi(context);
const CRON_SECRET = "chat-event-v9-backfill-secret";

describe("GET /api/cron/backfill-chat-events-v9", () => {
  it("rejects unauthorized cron requests", async () => {
    mockEnv("CRON_SECRET", CRON_SECRET);
    const cron = setupApp({
      context,
      routes: cronBackfillChatEventsV9Routes,
    })(cronBackfillChatEventsV9Contract);

    const response = await accept(
      cron.backfill({
        headers: { authorization: "Bearer wrong-secret" },
      }),
      [401],
    );
    expect(response.status).toBe(401);
  });

  it(
    "reports zero remaining owner backfill and followups after new chat event writes",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CRON_SECRET", CRON_SECRET);
      const cron = (
        await setupApp({
          context,
          routes: cronBackfillChatEventsV9Routes,
          isolatePg: true,
        })
      )(cronBackfillChatEventsV9Contract);

      const actor = bdd.user();
      const owner = await publicChatActor(context, { actor });
      await owner.sendChatRun(actor, {
        prompt: "Verify new chat_events populate owner columns",
      });
      await flushWaitUntilForTest();

      const result = await accept(
        cron.backfill({
          headers: { authorization: `Bearer ${CRON_SECRET}` },
        }),
        [200],
      );
      expect(result.body).toMatchObject({
        success: true,
        backfilledOwnerRows: 0,
        deletedFollowupsRows: 0,
        hasRemainingOwnerBackfill: false,
        hasRemainingFollowups: false,
        hasRemaining: false,
      });
    },
  );
});
