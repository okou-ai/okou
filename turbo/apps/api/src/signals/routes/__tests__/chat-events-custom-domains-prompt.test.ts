import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const { cancelChatRun } = createChatEventsFixture(context);

describe("custom-domain CLI guidance in the dispatched system prompt", () => {
  it("includes custom-domain instructions in the dispatched system prompt", async () => {
    const owned = await publicChatActor(context);
    const { actor } = owned;
    await owned.run(async () => {
      const run = await owned.sendChatRun(actor, {
        prompt: "Connect my website's custom domain",
      });
      const { execution } = await owned.runExecution(run.runId);
      const prompt = execution.appendSystemPrompt ?? "";
      expect(prompt).toContain("okou host domain --help");
      expect(prompt).toContain("okou host domain add <site> <hostname>");
      expect(prompt).toContain("okou host domain verify <site> <hostname>");
      expect(prompt).toContain("additional certificate TXT records");
      expect(prompt).toContain("Only after all checks are ready");
      expect(prompt).toContain("Do not poll or guess DNS targets");
      expect(prompt).toContain("keeping connected domains active");
      expect(prompt).toContain("paid-subscription requirement");
      expect(prompt).toContain("Preserve the website's existing visibility");
      await cancelChatRun(actor, run.runId);
    });
  });
});
