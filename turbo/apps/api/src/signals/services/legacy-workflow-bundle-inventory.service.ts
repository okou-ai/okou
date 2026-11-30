import { contentBundleSchema } from "@okouai/api-contracts/contracts/content-bundle";
import { workflowAttachmentsSchema } from "@okouai/api-contracts/contracts/workflow-attachments";
import {
  contentBundleKey,
  readContentBundle,
} from "@okouai/core/content-bundle";
import { isMigratedWorkflowAttachment } from "@okouai/core/single-agent-migration";
import {
  extractInstructionFromSkillMd,
  synthesizeWorkflowSkillMd,
} from "@okouai/core/skill-document";
import { parseSkillFrontmatter } from "@okouai/core/skill-frontmatter";
import { workflowAttachmentMetadata } from "@okouai/core/workflow-attachment-bundle";
import { workflows } from "@okouai/db/schema/workflow";
import { command } from "ccstate";
import { and, asc, gt, isNull, sql } from "drizzle-orm";
import { env } from "../../lib/env";
import { db$ } from "../external/db";
import { downloadS3BufferWithMaxBytes$ } from "../external/s3";
import { settleIncludingAbort } from "../utils";
import { assertWorkflowAttachmentOwner } from "./workflow-attachment-cleanup.service";

const INVENTORY_BUDGET_MS = 15_000;

type InventoryCandidate = Pick<
  typeof workflows.$inferSelect,
  | "id"
  | "orgId"
  | "name"
  | "description"
  | "instruction"
  | "attachments"
  | "contentBundle"
>;

const inspectBundle$ = command(
  async ({ set }, row: InventoryCandidate, signal: AbortSignal) => {
    const reference = contentBundleSchema.parse(row.contentBundle);
    const attachments = workflowAttachmentsSchema.parse(row.attachments);
    const inherited =
      attachments.kind === "bundle" &&
      isMigratedWorkflowAttachment({
        orgId: row.orgId,
        workflowId: row.id,
        objectKey: attachments.objectKey,
      });
    if (attachments.kind === "bundle" && !inherited) {
      assertWorkflowAttachmentOwner(row.orgId, row.id, attachments.objectKey);
    }

    const archive = await set(
      downloadS3BufferWithMaxBytes$,
      {
        bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
        key: contentBundleKey(reference.sha256),
        maxBytes: reference.archiveBytes,
      },
      signal,
    );
    signal.throwIfAborted();
    const files = readContentBundle(archive, reference);
    const skill = files.find((file) => {
      return file.path === "SKILL.md";
    });
    const instruction = (row.instruction ?? "").trim();
    const decoder = new TextDecoder("utf-8", { fatal: true });

    if (!skill) {
      const legacy = files[0];
      if (
        !row.name.endsWith("--instruction") ||
        attachments.kind !== "empty" ||
        files.length !== 1 ||
        legacy?.path !== "instructions.md" ||
        decoder.decode(legacy.content).trim() !== instruction
      ) {
        throw new Error("Unrecognized legacy Workflow document");
      }
      return "documentOnly" as const;
    }

    const metadata = workflowAttachmentMetadata(
      files.filter((file) => {
        return file.path !== "SKILL.md";
      }),
    );
    const expectedAttachments =
      attachments.kind === "bundle" ? attachments.files : [];
    if (JSON.stringify(metadata) !== JSON.stringify(expectedAttachments)) {
      throw new Error("Workflow bundle attachment metadata differs");
    }

    const expectedDocument = Buffer.from(
      synthesizeWorkflowSkillMd(row),
      "utf8",
    );
    if (skill.content.equals(expectedDocument)) {
      return inherited ? ("attachmentOnly" as const) : ("canonical" as const);
    }
    const source = decoder.decode(skill.content);
    if (
      !/^---\r?\n[\s\S]*?\r?\n---(?:\r?\n|$)/u.test(source) ||
      !parseSkillFrontmatter(source).name ||
      extractInstructionFromSkillMd(source) !== instruction
    ) {
      throw new Error(
        "Workflow bundle document cannot be reconciled with its row",
      );
    }
    return inherited
      ? ("documentAndAttachment" as const)
      : ("documentOnly" as const);
  },
);

export const inventoryLegacyWorkflowBundles$ = command(
  async (
    { get, set },
    { after, limit }: { readonly after?: string; readonly limit: number },
    signal: AbortSignal,
  ) => {
    const budget = AbortSignal.timeout(INVENTORY_BUDGET_MS);
    const workSignal = AbortSignal.any([signal, budget]);
    const rows = await get(db$)
      .select({
        id: workflows.id,
        orgId: workflows.orgId,
        name: workflows.name,
        description: workflows.description,
        instruction: workflows.instruction,
        attachments: workflows.attachments,
        contentBundle: workflows.contentBundle,
      })
      .from(workflows)
      .where(
        and(
          isNull(workflows.officialDefinitionName),
          after === undefined ? undefined : gt(workflows.id, after),
          sql`(
            strpos(${workflows.name}, '--wf-') > 0
            OR right(${workflows.name}, length('--instruction')) = '--instruction'
            OR (
              ${workflows.attachments}->>'kind' = 'bundle' AND (
                split_part(${workflows.attachments}->>'objectKey', '/', 2) IS DISTINCT FROM ${workflows.orgId}
                OR split_part(${workflows.attachments}->>'objectKey', '/', 3) IS DISTINCT FROM ${workflows.id}::text
              )
            )
          )`,
        ),
      )
      .orderBy(asc(workflows.id))
      .limit(limit + 1);
    signal.throwIfAborted();
    const counts = {
      canonical: 0,
      documentOnly: 0,
      attachmentOnly: 0,
      documentAndAttachment: 0,
      unresolved: 0,
    };
    let lastCompleted: string | null = null;
    let inspected = 0;
    for (const row of rows.slice(0, limit)) {
      if (budget.aborted) {
        break;
      }
      // A failed archive is a counted item. A request budget expiry leaves the
      // item unconsumed so the next page can retry it.
      const result = await settleIncludingAbort(() => {
        return set(inspectBundle$, row, workSignal);
      });
      signal.throwIfAborted();
      if (budget.aborted) {
        break;
      }
      counts[result.ok ? result.value : "unresolved"]++;
      lastCompleted = row.id;
      inspected++;
    }
    if (inspected === 0 && rows.length > 0) {
      return null;
    }
    return {
      ...counts,
      nextCursor: inspected < rows.length ? lastCompleted : null,
    };
  },
);
