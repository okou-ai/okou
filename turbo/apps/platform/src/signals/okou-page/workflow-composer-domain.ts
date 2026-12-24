import type { ComposerWorkflow } from "@okouai/api-contracts/contracts/workflows";
import type { WorkspaceSkill } from "@okouai/api-contracts/contracts/workspaces";
import { SUGGESTIONS_PER_SOURCE } from "./chat-thread-suggestion-domain.ts";

/**
 * Names that start with the query rank above names that contain it later,
 * then above fuzzy and description matches. Within a rank, recently used
 * workflows lead, then names in order. A typed query keeps the best three;
 * the empty overview lists every workflow.
 */
export function findWorkflowQueryMatches(
  workflows: readonly ComposerSlashWorkflow[],
  query: string,
  recentIds: readonly string[],
): readonly ComposerSlashWorkflowMatch[] {
  const normalizedQuery = query.toLowerCase();
  const recency = new Map(
    recentIds.map((id, index) => {
      return [id, index] as const;
    }),
  );
  const matches: {
    workflow: ComposerSlashWorkflowMatch;
    rank: number;
  }[] = [];

  for (const workflow of workflows) {
    const normalizedName = workflow.name.toLowerCase();
    const start = normalizedName.indexOf(normalizedQuery);
    if (start !== -1) {
      matches.push({
        workflow: {
          ...workflow,
          matchRanges: query ? [{ start, end: start + query.length }] : [],
        },
        rank: start === 0 ? 0 : 1,
      });
      continue;
    }
    if (normalizedQuery.length >= 3) {
      const match = findWorkflowSubsequence(normalizedName, normalizedQuery);
      if (match) {
        matches.push({
          workflow: { ...workflow, matchRanges: match },
          rank: 2,
        });
        continue;
      }
    }
    if (workflow.description?.toLowerCase().includes(normalizedQuery)) {
      matches.push({ workflow: { ...workflow, matchRanges: [] }, rank: 2 });
    }
  }

  const ranked = matches
    .sort((left, right) => {
      return (
        left.rank - right.rank ||
        (recency.get(left.workflow.id) ?? Number.MAX_SAFE_INTEGER) -
          (recency.get(right.workflow.id) ?? Number.MAX_SAFE_INTEGER) ||
        left.workflow.name.localeCompare(right.workflow.name, "en") ||
        left.workflow.id.localeCompare(right.workflow.id, "en")
      );
    })
    .map((match) => {
      return match.workflow;
    });
  return query ? ranked.slice(0, SUGGESTIONS_PER_SOURCE) : ranked;
}

function findWorkflowSubsequence(
  name: string,
  query: string,
): readonly WorkflowMatchRange[] | null {
  const ranges: WorkflowMatchRange[] = [];
  let offset = 0;

  // Keep numeric identifiers contiguous while allowing letters to skip ahead.
  for (const [part] of query.matchAll(/\d+|\D/g)) {
    const start = name.indexOf(part, offset);
    if (start === -1) {
      return null;
    }
    offset = start + part.length;
    const previous = ranges.at(-1);
    if (previous?.end === start) {
      ranges[ranges.length - 1] = { start: previous.start, end: offset };
    } else {
      ranges.push({ start, end: offset });
    }
  }

  return ranges;
}

export interface SlashWorkflowRange {
  readonly start: number;
  readonly end: number;
  readonly query: string;
}

export interface ComposerSlashWorkspaceSkill {
  readonly workspaceId: string;
  readonly path: string;
  readonly scope: "workspace" | "personal";
  readonly argumentHint: string | null;
}

export interface ComposerSlashWorkflow {
  readonly id: string;
  readonly name: string;
  readonly displayName: string | null;
  readonly description: string | null;
  readonly token: string;
  readonly workspaceSkill?: ComposerSlashWorkspaceSkill;
}

interface WorkflowMatchRange {
  readonly start: number;
  readonly end: number;
}

export interface ComposerSlashWorkflowMatch extends ComposerSlashWorkflow {
  readonly matchRanges: readonly WorkflowMatchRange[];
}

export function findActiveSlashWorkflowRange(
  value: string,
  caretIndex: number,
): SlashWorkflowRange | null {
  if (caretIndex < 0 || caretIndex > value.length) {
    return null;
  }

  const beforeCaret = value.slice(0, caretIndex);
  const match = /(?:^|\s)\/((?:create\s+[a-z]*)|[\p{L}\p{M}\p{N}-]*)$/iu.exec(
    beforeCaret,
  );
  if (!match) {
    return null;
  }

  const query = match[1] ?? "";
  const slashOffset = match[0].lastIndexOf("/");
  const start = beforeCaret.length - match[0].length + slashOffset;
  return { start, end: caretIndex, query };
}

/** Only a standalone workflow slug can need decoration or count as a use. */
export function hasWorkflowTokenCandidate(text: string): boolean {
  return /(?:^|\s)\/[a-z0-9][a-z0-9-]*[a-z0-9](?=\s|$)/u.test(text);
}

export function workflowTokenPattern(
  workflowNames: readonly string[],
): RegExp | null {
  if (workflowNames.length === 0) {
    return null;
  }

  const escaped = workflowNames.map((name) => {
    return name.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`);
  });
  return new RegExp(`(?:^|\\s)/(?:${escaped.join("|")})(?=$|\\s)`, "g");
}

export function buildComposerSlashWorkflows(
  workflows: readonly ComposerWorkflow[],
  workspaceContext?: {
    readonly workspaceId: string;
    readonly skills: readonly WorkspaceSkill[];
  } | null,
): readonly ComposerSlashWorkflow[] {
  const workflowRows: ComposerSlashWorkflow[] = workflows.map((workflow) => {
    const name = workflow.name;
    return {
      id: workflow.id,
      name,
      displayName: workflow.displayName,
      description: workflow.description,
      token: `/${name}`,
    };
  });
  if (!workspaceContext || workspaceContext.skills.length === 0) {
    return workflowRows;
  }
  const skillRows: ComposerSlashWorkflow[] = workspaceContext.skills.map(
    (skill) => {
      return {
        id: `workspace-skill:${workspaceContext.workspaceId}:${skill.scope}:${skill.name}:${skill.path}`,
        name: skill.name,
        displayName: skill.name,
        description: skill.description,
        token: `/${skill.name}`,
        workspaceSkill: {
          workspaceId: workspaceContext.workspaceId,
          path: skill.path,
          scope: skill.scope,
          argumentHint: skill.argumentHint,
        },
      };
    },
  );
  return [...skillRows, ...workflowRows];
}
