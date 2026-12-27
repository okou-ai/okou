import { command, computed, state, type Command } from "ccstate";
import { skillImportSessionsContract } from "@okouai/api-contracts/client/skill-import";
import type { WorkflowImportSource } from "@okouai/api-contracts/contracts/workflows";
import { buildSkillImportPrompt } from "@okouai/core/skill-import-prompt";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { rootVersion$ } from "../root-signal.ts";
import { writeToClipboard } from "../okou-page/clipboard.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";

export type SkillImportProvider = WorkflowImportSource;
const SESSION_MIN_REMAINING_MS = 5 * 60 * 1000;

export const skillImportOwner$ = computed((get) => {
  return { member: get(authenticatedSessionKey$), root: get(rootVersion$) };
});

interface ImportSession {
  readonly owner: ReturnType<typeof skillImportOwner$.read>;
  readonly provider: SkillImportProvider;
  readonly onboardingImportKey?: string;
  readonly id: string;
  readonly expiresAt: number;
  readonly prompt: string;
}

export function createSkillImportSignals(onCopied$?: Command<void, []>) {
  const credentials$ = state<ImportSession | null | undefined>(undefined);
  const session$ = computed((get) => {
    const session = get(credentials$);
    return session && session.owner !== get(skillImportOwner$)
      ? undefined
      : session;
  });
  const resultsVersion$ = state(0);
  const imported$ = computed(async (get) => {
    const session = get(session$);
    if (!session) {
      return [];
    }
    get(resultsVersion$);
    const result = await accept(
      get(apiClient$)(skillImportSessionsContract).listSkills({
        params: { sessionId: session.id },
      }),
      [200],
    );
    return result.body;
  });

  const reloadImported$ = command(({ set }) => {
    set(resultsVersion$, (version) => {
      return version + 1;
    });
  });
  const copyPrompt$ = command(async ({ get, set }, signal: AbortSignal) => {
    const session = get(session$);
    if (!session) {
      return false;
    }
    const copied = await writeToClipboard(session.prompt);
    signal.throwIfAborted();
    if (copied && onCopied$) {
      set(onCopied$);
    }
    return copied;
  });
  const start$ = command(
    async (
      { get, set },
      provider: SkillImportProvider,
      onboardingImportKey: string | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const owner = get(skillImportOwner$);
      const session = get(session$);
      if (
        session &&
        session.provider === provider &&
        session.onboardingImportKey === onboardingImportKey &&
        session.expiresAt - now() > SESSION_MIN_REMAINING_MS
      ) {
        set(reloadImported$);
      } else {
        set(credentials$, undefined);
        // The opener and the prompt are separate consumers. Never leave a
        // failed issuance looking like a credential still being prepared.
        using _issuance = {
          [Symbol.dispose]() {
            if (
              !signal.aborted &&
              owner === get(skillImportOwner$) &&
              get(credentials$) === undefined
            ) {
              set(credentials$, null);
            }
          },
        };
        const { body } = await accept(
          get(apiClient$)(skillImportSessionsContract).create({
            body: { provider, onboardingImportKey },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
        signal.throwIfAborted();
        if (owner !== get(skillImportOwner$)) {
          return;
        }
        set(credentials$, {
          owner,
          provider,
          onboardingImportKey,
          id: body.sessionId,
          expiresAt: Date.parse(body.expiresAt),
          prompt: buildSkillImportPrompt({
            ...body,
            provider,
            onboarding: onboardingImportKey !== undefined,
          }),
        });
      }
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic: "skillImportChanged",
          invalidations: [reloadImported$],
        },
        signal,
      );
    },
  );
  return { session$, imported$, copyPrompt$, start$ };
}

export type SkillImportSignals = ReturnType<typeof createSkillImportSignals>;
