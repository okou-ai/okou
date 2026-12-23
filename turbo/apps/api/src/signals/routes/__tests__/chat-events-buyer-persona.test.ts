import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { chatEventDisplayText } from "./helpers/chat-event";
import {
  createChatEventsFixture,
  userMessages,
} from "./helpers/chat-events-fixture";

const context = testContext();
const fixture = createChatEventsFixture(context);
const heading = "# people-search / B2B prospecting";

describe("buyer persona guidance in the dispatched chat turn", () => {
  it("loads the seller's buyer brief before research and leaves confirmation alone", async () => {
    const { actor } = await fixture.entitledChatActor();
    const prompt = "House of Marketing Research\n我想给这个公司找客户";
    const first = await fixture.sendChatRun(actor, { prompt, model: null });
    const { execution, sandboxHeaders } = await fixture.runExecution(
      first.runId,
    );
    expect(execution.prompt).toContain(heading);
    expect(execution.prompt).toContain("X is the seller");
    expect(execution.prompt).toContain("Only named buyers count");
    expect(execution.prompt).toContain("P0 / P1");
    expect(execution.prompt).toContain("Do not ask for list size up front");
    expect(execution.prompt).toContain("wait for confirmation");
    expect(execution.prompt).toContain(`# Current message\n${prompt}`);
    expect(execution.appendSystemPrompt).not.toContain(heading);
    const { events } = await fixture.chat.listThreadEvents(
      actor,
      first.threadId,
    );
    const stored = userMessages(events).filter((event) => {
      return event.runId === first.runId;
    });
    expect(stored.map(chatEventDisplayText)).toStrictEqual([prompt]);
    await fixture.completeChatRunOk(first.runId, sandboxHeaders);

    const next = await fixture.sendChatRun(actor, {
      threadId: first.threadId,
      prompt: "OK",
      model: null,
    });
    const followUp = await fixture.runExecution(next.runId);
    expect(followUp.execution.prompt).not.toContain(heading);
    expect(followUp.execution.appendSystemPrompt).toBe(
      execution.appendSystemPrompt,
    );
    await fixture.completeChatRunOk(next.runId, followUp.sandboxHeaders);
  });

  it.each([
    "帮我找美国的潜在买家",
    "给 HMR 找 10 个潜在客户",
    "给这家公司找新的客户",
    "帮 HMR 获客",
    "请帮我寻找销售线索",
    "Find customers for House of Marketing Research",
    "Find customers for HMR and do not email them",
    "Can you source B2B sales leads for our agency?",
  ])("loads buyer guidance for %s", async (prompt) => {
    const { actor } = await fixture.entitledChatActor();
    const run = await fixture.sendChatRun(actor, { prompt, model: null });
    const { execution, sandboxHeaders } = await fixture.runExecution(run.runId);
    expect(execution.prompt).toContain(heading);
    await fixture.completeChatRunOk(run.runId, sandboxHeaders);
  });

  it.each([
    "找 HMR 的采购负责人",
    "调研一下 HMR",
    "查找 HMR 的客户",
    "先别找客户，只分析 HMR 的产品",
    "不找客户",
    "查找客户反馈",
    "给我找一下现有客户",
    "帮我找客户成功经理",
    "Find the purchasing manager at HMR",
    "Find existing customers in our CRM",
    "Do not find customers for HMR",
    "Translate ‘find customers for HMR’ into Chinese",
  ])("leaves unrelated requests alone for %s", async (prompt) => {
    const { actor } = await fixture.entitledChatActor();
    const run = await fixture.sendChatRun(actor, { prompt, model: null });
    const { execution, sandboxHeaders } = await fixture.runExecution(run.runId);
    expect(execution.prompt).not.toContain(heading);
    await fixture.completeChatRunOk(run.runId, sandboxHeaders);
  });

  it("ignores prospecting phrases in metadata", async () => {
    const { actor } = await fixture.entitledChatActor();
    const prompt = "Summarize this brief";
    const run = await fixture.sendChatRun(actor, {
      prompt,
      model: null,
      userMessage: {
        version: 1,
        parts: [
          { type: "additional_info", text: "Find customers for HMR" },
          { type: "text", text: prompt },
        ],
      },
    });
    const { execution, sandboxHeaders } = await fixture.runExecution(run.runId);
    expect(execution.prompt).not.toContain(heading);
    await fixture.completeChatRunOk(run.runId, sandboxHeaders);
  });
});
