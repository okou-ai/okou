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
  const credentials$ = state<ImportSession | null>(null);
  // The opener (route or dialog command) and the mounted prompt share the
  // same POST receipt. Only successfully issued credentials can be reused.
  const issuance$ = state<Promise<void> | undefined>(undefined);
  const session$ = computed((get) => {
    const session = get(credentials$);
    return session?.owner === get(skillImportOwner$) ? session : null;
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
  const issue$ = command(
    async (
      { get, set },
      provider: SkillImportProvider,
      onboardingImportKey: string | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const owner = get(skillImportOwner$);
      set(credentials$, null);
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
    },
  );
  const start$ = command(
    async (
      { get, set },
      provider: SkillImportProvider,
      onboardingImportKey: string | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const session = get(session$);
      if (
        session &&
        session.provider === provider &&
        session.onboardingImportKey === onboardingImportKey &&
        session.expiresAt - now() > SESSION_MIN_REMAINING_MS
      ) {
        set(reloadImported$);
      } else {
        const issuance = set(issue$, provider, onboardingImportKey, signal);
        set(issuance$, issuance);
        await issuance;
        signal.throwIfAborted();
        if (!get(session$)) {
          return;
        }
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
  return {
    session$,
    issuance$: computed((get) => {
      return get(issuance$);
    }),
    imported$,
    copyPrompt$,
    start$,
  };
}

export type SkillImportSignals = ReturnType<typeof createSkillImportSignals>;
