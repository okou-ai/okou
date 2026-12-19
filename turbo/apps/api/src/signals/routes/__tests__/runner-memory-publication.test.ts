import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { createPublicRunnerMemory } from "./helpers/public-runner-memory";
import { readonlyConnectorSkills } from "./helpers/readonly-connector-skills";

const context = testContext();

test(
  "memory-publication-authorization-006 gives the next assigned Runner the newly published memory version",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const writer = await memory.startExecution(
        "Remember the Monday review notes",
      );
      const version = await memory.publish(writer, [
        { path: "notes.md", content: "Review Monday metrics." },
      ]);
      expect(version).not.toBe(writer.memory.versionId);
      const reader = await memory.startExecution("Read the review notes");
      expect(reader.memory).toMatchObject({
        storageId: writer.memory.storageId,
        versionId: version,
        archiveUrl: expect.any(String),
      });
    });
  },
);

test(
  "memory-publication-authorization-007 (1/2) retains the published winner when a stale Run commits another candidate",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const [winner, stale] = await Promise.all([
        memory.startExecution("Summarize the accepted review"),
        memory.startExecution("Draft an independent copy of the notes"),
      ]);
      expect(stale.memory.versionId).toBe(winner.memory.versionId);
      const draft = await memory.prepare(stale, [
        { path: "notes.md", content: "An earlier draft." },
      ]);
      const version = await memory.publish(winner, [
        { path: "notes.md", content: "The final review." },
      ]);
      expect(draft.versionId).not.toBe(version);
      const writeback = {
        runId: stale.run.runId,
        storageId: stale.memory.storageId,
        parentVersionId: stale.memory.versionId,
      };
      await memory.webhooks.requestAgentStorageCommit(
        {
          ...writeback,
          versionId: draft.versionId,
          files: draft.files,
        },
        stale.headers,
        [409],
      );
      await memory.webhooks.requestAgentStorageCommit(
        {
          ...writeback,
          versionId: stale.memory.versionId,
          files: [],
        },
        stale.headers,
        [200],
      );
      await memory.webhooks.requestAgentComplete(
        {
          runId: stale.run.runId,
          exitCode: 1,
          error: "The earlier draft was discarded",
        },
        stale.headers,
        [200],
      );
      const reader = await memory.startExecution("Review the saved notes");
      expect(reader.memory.versionId).toBe(version);
    });
  },
);

test(
  "memory-publication-authorization-007 (2/2) gives a later Run the reviewed consolidation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const first = await memory.startExecution("Publish the approved notes");
      const approved = await memory.publish(first, [
        { path: "notes.md", content: "Weekly results." },
      ]);
      const reviewer = await memory.startExecution(
        "Consolidate the reviewed notes",
      );
      expect(reviewer.memory.versionId).toBe(approved);
      const reviewed = await memory.publish(reviewer, [
        { path: "notes.md", content: "Weekly results and decisions." },
      ]);
      expect(reviewed).not.toBe(approved);
      const reader = await memory.startExecution("Read the consolidated notes");
      expect(reader.memory.versionId).toBe(reviewed);
    });
  },
);

test(
  "run-reads.bdd-010 continues the saved Claude session with its previous skills and authorized memory",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const memory = createPublicRunnerMemory(context);
    const chat = createChatEventsFixture(context);
    await memory.run(async () => {
      await memory.initializeNative();
      await chat.connectors.updateFeatureSwitches(memory.actor, {
        [FeatureSwitchKey.OnDemandConnectorSkills]: false,
      });
      memory.installObjects();
      const [skill] = await readonlyConnectorSkills(context, memory.actor, [
        "Project review",
      ]);
      if (!skill) {
        throw new Error("Expected the connected read-only skill");
      }
      const original = await memory.startExecution(
        "Write the original project notes",
      );
      expect(original.memory).toMatchObject({
        empty: true,
        missingRootPolicy: "preserveParentVersion",
      });
      expect(original.memory.archiveUrl).toBeUndefined();
      expect(
        original.execution.startupInputs.contentBundles.skills,
      ).toContainEqual(
        expect.objectContaining({
          name: skill.name,
          bundle: expect.objectContaining({
            sha256: skill.sha256,
            archiveBytes: skill.archiveBytes,
          }),
        }),
      );
      const candidate = await memory.prepare(original, [
        { path: "notes.md", content: "Record a measured result." },
      ]);
      const writeback = {
        runId: original.run.runId,
        storageId: original.memory.storageId,
        parentVersionId: original.memory.versionId,
      };
      await memory.webhooks.requestAgentStorageCommit(
        {
          ...writeback,
          versionId: candidate.versionId,
          files: candidate.files,
        },
        original.headers,
        [200],
      );
      const calls = context.mocks.s3.send.mock.calls.length;
      const presigns = context.mocks.s3.getSignedUrl.mock.calls.length;
      const repeated = await memory.webhooks.requestAgentStoragePrepare(
        {
          ...writeback,
          files: candidate.files,
        },
        original.headers,
        [200],
      );
      expect(repeated.body).toStrictEqual({
        versionId: candidate.versionId,
        existing: true,
      });
      expect(context.mocks.s3.send.mock.calls).toHaveLength(calls);
      expect(context.mocks.s3.getSignedUrl.mock.calls).toHaveLength(presigns);
      const empty = await memory.webhooks.requestAgentStoragePrepare(
        {
          ...writeback,
          files: [],
        },
        original.headers,
        [200],
      );
      expect(empty.body).toMatchObject({
        versionId: original.memory.versionId,
        existing: true,
      });
      await memory.webhooks.requestAgentStorageCommit(
        {
          ...writeback,
          versionId: original.memory.versionId,
          files: [],
        },
        original.headers,
        [200],
      );
      await memory.completePublication(original, candidate.versionId);
      await flushWaitUntilForTest();
      const continuation = await chat.sendChatRun(memory.actor, {
        threadId: original.run.threadId,
        prompt: "Continue the project notes",
        model: "claude-fable-5-1",
      });
      memory.registerRun(continuation.runId);
      const resumed = await memory.api.executionInput(continuation.runId);
      memory.registerExecution(continuation.runId, resumed.sandboxToken);
      expect(resumed.vars).toStrictEqual(original.execution.vars);
      expect(resumed.continueSession).toBeTruthy();
      expect(resumed.startupInputs.memory).toMatchObject({
        storageId: original.memory.storageId,
        missingRootPolicy: "preserveParentVersion",
      });
      expect(resumed.startupInputs.contentBundles.skills).toContainEqual(
        expect.objectContaining({
          name: skill.name,
          bundle: expect.objectContaining({
            sha256: skill.sha256,
            archiveBytes: skill.archiveBytes,
          }),
        }),
      );
    });
  },
);
