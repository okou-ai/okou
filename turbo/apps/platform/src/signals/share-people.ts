import { command, computed, state, type Command, type Computed } from "ccstate";
import type {
  ArtifactShareAccount,
  ArtifactShareRole,
  ArtifactVisibilityValue,
  ArtifactUserShareEntry,
  ArtifactEmailInvitation,
} from "@okouai/api-contracts/contracts/artifact-access";
import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import { artifactShareEmailSchema } from "@okouai/api-contracts/validators/artifact-access";
import { toast } from "@okouai/ui/components/ui/sonner";
import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { apiClient$, type ApiClientFactory } from "./api-client.ts";
import { debounceCommand, resetSignal, throttleCommand } from "./utils.ts";

export type ArtifactAudienceChoice =
  | ArtifactVisibilityValue
  | {
      readonly visibility: ArtifactVisibilityValue;
      readonly role: ArtifactShareRole;
    };
export function audienceOf(choice: ArtifactAudienceChoice) {
  return typeof choice === "string" ? choice : choice.visibility;
}

export function createAudienceChange(
  persist$: Command<Promise<void>, [ArtifactAudienceChoice, AbortSignal]>,
  clearCopy$: Command<void, []>,
) {
  const pending$ = state<ArtifactVisibilityValue | null>(null);
  const save$ = throttleCommand(
    command(({ set }, choice: ArtifactAudienceChoice, signal: AbortSignal) => {
      set(clearCopy$);
      return set(persist$, choice, signal);
    }),
    0,
  );
  return {
    // The menu shows the latest queued choice only while saving. A failed
    // save returns it to the server-confirmed audience.
    pending$: computed((get) => {
      return get(pending$);
    }),
    change$: command(
      ({ set }, choice: ArtifactAudienceChoice, signal: AbortSignal) => {
        set(pending$, audienceOf(choice));
        return set(save$, choice, signal);
      },
    ),
  };
}

export interface SharePeopleResource {
  readonly roles?: boolean;
  readonly artifactId: string;
}

export type ShareRecipientInput = (
  | { readonly userId: string }
  | { readonly email: string }
  | { readonly invitationId: string }
) & { readonly role?: ArtifactShareRole };
export type ShareRecipientKey = string | { readonly invitationId: string };
type SharePerson = ArtifactUserShareEntry | ArtifactEmailInvitation;

function createPeopleSearch(
  resource$: Computed<Promise<SharePeopleResource | null>>,
) {
  const input$ = state("");
  const searchOpen$ = state(false);
  const suggestedAccounts$ = state<readonly ArtifactShareAccount[]>([]);
  const setSearchOpen$ = command(({ set }, open: boolean) => {
    set(searchOpen$, open);
  });
  const resetSearch$ = resetSignal();
  const validEmail$ = computed((get) => {
    return artifactShareEmailSchema.safeParse(get(input$)).success;
  });
  const search$ = debounceCommand(
    command(async ({ get, set }, query: string, signal: AbortSignal) => {
      const resource = await get(resource$);
      signal.throwIfAborted();
      if (!resource) {
        set(suggestedAccounts$, []);
        return [];
      }
      const result = await accept(
        get(apiClient$)(artifactAccessContract).searchShareAccounts({
          params: { artifactId: resource.artifactId },
          query: { query },
          fetchOptions: { signal, cache: "no-store" },
        }),
        [200],
        signal,
      );
      set(suggestedAccounts$, result.body.accounts);
      return result.body.accounts;
    }),
    300,
  );
  const change$ = command(
    async (
      { set },
      input: string | { value: string; suggestOnFocus: boolean; open?: true },
      parentSignal: AbortSignal,
    ) => {
      parentSignal.throwIfAborted();
      if (typeof input !== "string" && input.open) {
        set(setSearchOpen$, true);
      }
      const value = typeof input === "string" ? input : input.value;
      const suggestOnFocus = typeof input !== "string" && input.suggestOnFocus;
      const signal = set(resetSearch$, parentSignal);
      set(input$, value);
      if (value.trim().length < 2 && !(suggestOnFocus && !value.trim())) {
        set(suggestedAccounts$, []);
        return [];
      }
      return await set(search$, value.trim(), signal);
    },
  );
  const clear$ = command(({ set }) => {
    set(resetSearch$);
    set(input$, "");
    set(suggestedAccounts$, []);
    set(searchOpen$, false);
  });
  return {
    input$: computed((get) => {
      return get(input$);
    }),
    validEmail$,
    suggestedAccounts$: computed((get) => {
      return get(suggestedAccounts$);
    }),
    change$,
    clear$,
    searchOpen$: computed((get) => {
      return get(searchOpen$);
    }),
    setSearchOpen$,
  };
}

function createPeopleList(
  resource$: Computed<Promise<SharePeopleResource | null>>,
) {
  const revision$ = state(0);
  const reload$ = command(({ set }) => {
    set(revision$, (version) => {
      return version + 1;
    });
  });
  const request$ = state<
    | ((
        client: ApiClientFactory,
        resource: SharePeopleResource,
      ) => Promise<SharePerson[]>)
    | null
  >(null);
  const shares$ = computed(async (get) => {
    get(revision$);
    const request = get(request$);
    if (!request) {
      return null;
    }
    const resource = await get(resource$);
    if (!resource) {
      return null;
    }
    return request(get(apiClient$), resource);
  });
  const open$ = command(({ set }, signal: AbortSignal) => {
    set(request$, () => {
      return async (
        client: ApiClientFactory,
        resource: SharePeopleResource,
      ) => {
        signal.throwIfAborted();
        const response = await accept(
          client(artifactAccessContract).listShares({
            params: { artifactId: resource.artifactId },
            fetchOptions: { cache: "no-store", signal },
          }),
          [200],
          signal,
        );
        return [...response.body.shares, ...response.body.invitations];
      };
    });
  });
  return { shares$, reload$, open$ };
}

function createRoleChange(
  resource$: Computed<Promise<SharePeopleResource | null>>,
  reload$: Command<void, []>,
) {
  return command(
    async (
      { get, set },
      recipient: (
        { readonly userId: string } | { readonly invitationId: string }
      ) & { readonly role: ArtifactShareRole },
      signal: AbortSignal,
    ) => {
      const resource = await get(resource$);
      signal.throwIfAborted();
      if (!resource) {
        return;
      }
      const client = get(apiClient$)(artifactAccessContract);
      await accept(
        "invitationId" in recipient
          ? client.updateInvitationRole({
              params: {
                artifactId: resource.artifactId,
                invitationId: recipient.invitationId,
              },
              body: { role: recipient.role },
              fetchOptions: { signal },
            })
          : client.updateShareRole({
              params: {
                artifactId: resource.artifactId,
                userId: recipient.userId,
              },
              body: { role: recipient.role },
              fetchOptions: { signal },
            }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(reload$);
    },
  );
}

function createPeopleRemoval(
  resource$: Computed<Promise<SharePeopleResource | null>>,
  reload$: Command<void, []>,
) {
  return throttleCommand(
    command(
      async (
        { get, set },
        recipient: ShareRecipientKey,
        signal: AbortSignal,
      ) => {
        const resource = await get(resource$);
        signal.throwIfAborted();
        if (!resource) {
          return;
        }
        const client = get(apiClient$)(artifactAccessContract);
        await accept(
          typeof recipient === "string"
            ? client.removeShare({
                params: { artifactId: resource.artifactId, userId: recipient },
                fetchOptions: { signal },
              })
            : client.removeInvitation({
                params: {
                  artifactId: resource.artifactId,
                  invitationId: recipient.invitationId,
                },
                fetchOptions: { signal },
              }),
          [200],
          signal,
        );
        signal.throwIfAborted();
        set(reload$);
        toast.success(
          i18n.t(($) => {
            return $.artifacts.people.removed;
          }),
        );
      },
    ),
    0,
  );
}

export function createSharePeopleSignals(
  resource$: Computed<Promise<SharePeopleResource | null>>,
) {
  const search = createPeopleSearch(resource$);
  const inviteRole$ = state<ArtifactShareRole>("viewer");
  const chooseInviteRole$ = command(({ set }, role: ArtifactShareRole) => {
    set(inviteRole$, role);
  });
  const { shares$, reload$, open$ } = createPeopleList(resource$);
  const changeRole$ = createRoleChange(resource$, reload$);
  const share$ = throttleCommand(
    command(
      async (
        { get, set },
        recipient: string | ShareRecipientInput,
        signal: AbortSignal,
      ) => {
        const resource = await get(resource$);
        signal.throwIfAborted();
        if (!resource) {
          return;
        }
        if (
          typeof recipient !== "string" &&
          !("email" in recipient) &&
          recipient.role &&
          resource.roles
        ) {
          await set(
            changeRole$,
            { ...recipient, role: recipient.role },
            signal,
          );
          return;
        }
        if (typeof recipient !== "string" && "invitationId" in recipient) {
          return;
        }
        const body =
          typeof recipient === "string"
            ? (() => {
                const email = artifactShareEmailSchema.parse(recipient);
                const matched = get(search.suggestedAccounts$).find(
                  (account) => {
                    return account.email === email;
                  },
                );
                return matched ? { userId: matched.userId } : { email };
              })()
            : "userId" in recipient
              ? { userId: recipient.userId }
              : { email: artifactShareEmailSchema.parse(recipient.email) };
        await accept(
          get(apiClient$)(artifactAccessContract).addShare({
            params: { artifactId: resource.artifactId },
            body: {
              ...body,
              ...(resource.roles
                ? {
                    role:
                      typeof recipient === "string"
                        ? get(inviteRole$)
                        : recipient.role,
                  }
                : {}),
            },
            fetchOptions: { signal },
          }),
          [200, 202],
          signal,
        );
        signal.throwIfAborted();
        if (typeof recipient === "string") {
          set(search.clear$);
          set(inviteRole$, "viewer");
        }
        set(reload$);
        toast.success(
          i18n.t(($) => {
            return $.artifacts.people.invitationProcessed;
          }),
        );
      },
    ),
    0,
  );
  const remove$ = createPeopleRemoval(resource$, reload$);
  return {
    ...search,
    inviteRole$: computed((get) => {
      return get(inviteRole$);
    }),
    chooseInviteRole$,
    shares$,
    share$,
    remove$,
    open$,
  };
}
