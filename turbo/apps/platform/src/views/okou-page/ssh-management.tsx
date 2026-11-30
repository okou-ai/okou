import {
  requestRemoteLoginSave$,
  savedSshLoginEditor$,
  chooseSavedSshMethod$,
} from "../../signals/remote-login.ts";
import { sshCloudflareConfigId } from "../../signals/remote-resource-detail.ts";
import { RemoteSetupNavigation } from "./remote-setup-navigation.tsx";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { RemoteSecretInput } from "./remote-secret-input.tsx";
import {
  RemoteCredentialCard,
  RemoteCredentialReplacement,
} from "./remote-credential-card.tsx";
import { RemoteAddressHelp, SshPrivateKeyHelp } from "./remote-field-help.tsx";
import { RemoteConnectionSummary } from "./remote-connection-summary.tsx";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  useLastLoadable,
  useLastResolved,
  useGet,
  useLoadable,
  useSet,
} from "ccstate-react";
import { RemoteConnectionEditButton } from "./remote-connection-edit-button.tsx";
import { RemoteFormFooter } from "./remote-form-footer.tsx";
import {
  RemoteLoginPicker,
  RemoteSelectedLogin,
  RemoteLoginConfirmation,
} from "./remote-login-controls.tsx";
import {
  sshLoginPatch,
  type SshDialogState,
  sshCredentials$,
  sshCredentialEditor$,
  chooseSshCredential$,
  chooseSshAuthMethod$,
  replaceSshAuthentication$,
  openSshCredentialDialog$,
  sshConflict$,
  sshDialog$,
  openSshDialog$,
  closeSshDialog$,
  saveSsh$,
  sshSaveUncertain$,
  sshSaveMessage$,
  savedLoginPrivateKeyReader,
  importSshPrivateKeyFile$,
  mountSshPrivateKey$,
  mountSshForm$,
  sshConnectionModeEditor$,
  chooseSshConnectionMode$,
  usesTailscaleNetwork,
} from "../../signals/ssh.ts";
import { RemoteConnectionNetwork } from "./remote-connection-network.tsx";
import { ComputerNetworkSummary } from "./remote-computer-setup.tsx";
import {
  remoteSetup$,
  updateRemoteSetup$,
} from "../../signals/remote-control-setup.ts";
import {
  RemoteEditorFrame,
  RemoteUsernameHelp,
} from "./remote-editor-frame.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import { ExternalLink, KeyRound, LockKeyhole, Plus } from "lucide-react";
import {
  Button,
  DialogBody,
  Input,
  Textarea,
  SegmentControl,
  SegmentControlItem,
  Select,
  SelectTrigger,
  SelectValue,
  SelectContent,
  SelectItem,
} from "@okouai/ui";
import { SSH_HOST_MAX_LENGTH } from "@okouai/api-contracts/validators/ssh-connections";
import type {
  SshConnectionResponse,
  SshConnectionMode,
} from "@okouai/api-contracts/contracts/ssh-connections";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { AccessSelection } from "./ssh-cloudflare-access.tsx";
import { TailscaleSelection } from "./ssh-tailscale.tsx";
import { tailscaleConfigs$ } from "../../signals/tailscale.ts";
import {
  SSH_DISPLAY_NAME_MAX_LENGTH,
  SSH_USERNAME_MAX_LENGTH,
  SSH_PRIVATE_KEY_MAX_LENGTH,
  SSH_PASSPHRASE_MAX_LENGTH,
  SSH_PASSWORD_MAX_LENGTH,
} from "@okouai/api-contracts/validators/ssh-credentials";
import type { SshCredentialResponse } from "@okouai/api-contracts/contracts/ssh-credentials";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { SshLoadError } from "./ssh-load-error.tsx";
import { localizedSshError } from "../../lib/ssh-error.ts";
import { SshHostWarning } from "./ssh-connection-status.tsx";
import { RemoteHostDefaultToggle } from "./remote-access-controls.tsx";

function SshConnectionType({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const editor = useGet(sshConnectionModeEditor$);
  const choose = useSet(chooseSshConnectionMode$);
  const items = [
    {
      value: "direct",
      label: t(($) => {
        return $.ssh.cloudflare.direct;
      }),
    },
    {
      value: "cloudflare_access",
      label: t(($) => {
        return $.ssh.cloudflare.title;
      }),
    },
    {
      value: "tailscale",
      label: t(($) => {
        return $.tailscale.title;
      }),
    },
    {
      value: "tailscale_ssh",
      label: t(($) => {
        return $.ssh.tailscale.sshTitle;
      }),
    },
  ] satisfies { value: SshConnectionMode; label: string }[];
  return (
    <div className="grid gap-2">
      <span id="ssh-connection-mode">
        {t(($) => {
          return $.ssh.cloudflare.mode;
        })}
      </span>
      <Select
        items={items}
        value={editor.mode}
        onValueChange={(value, details) => {
          if (value === null) {
            details.cancel();
            return;
          }
          choose(value);
        }}
        disabled={disabled}
      >
        <SelectTrigger aria-labelledby="ssh-connection-mode">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {items.map((item) => {
            return (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
    </div>
  );
}

function SshConnectionName({
  connection,
}: {
  readonly connection: SshConnectionResponse | null;
}) {
  const { t } = useTranslation();
  return (
    <label className="grid gap-2">
      {t(($) => {
        return $.remoteControlSetup.name;
      })}
      <Input
        name="displayName"
        placeholder={t(($) => {
          return $.remoteControlSetup.namePlaceholder;
        })}
        required
        pattern=".*\S.*"
        maxLength={SSH_DISPLAY_NAME_MAX_LENGTH}
        defaultValue={connection?.displayName}
      />
      <span className="text-sm text-muted-foreground">
        {t(($) => {
          return $.remoteControlSetup.nameHelp;
        })}
      </span>
    </label>
  );
}

function GuidedSshEndpointFields({
  initialHost,
}: {
  readonly initialHost?: string;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshConnectionModeEditor$);
  const setup = useGet(remoteSetup$);
  const updateSetup = useSet(updateRemoteSetup$);
  return (
    <div className="grid gap-3">
      <div className="grid gap-2">
        <div className="flex items-center gap-1">
          <label htmlFor="guided-ssh-host">
            {t(($) => {
              return $.remoteControlSetup.address;
            })}
          </label>
          <RemoteAddressHelp route={editor.mode} />
        </div>
        <Input
          id="guided-ssh-host"
          name="host"
          value={setup?.address ?? initialHost ?? ""}
          onChange={(event) => {
            updateSetup({ address: event.currentTarget.value });
          }}
          required
          pattern=".*\S.*"
          maxLength={SSH_HOST_MAX_LENGTH}
        />
      </div>
      {editor.mode === "direct" && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.remoteControlSetup.directHelp;
          })}
        </p>
      )}
    </div>
  );
}

function GuidedSshConnectionName() {
  const { t } = useTranslation();
  const setup = useGet(remoteSetup$);
  return (
    <details className="text-sm">
      <summary className="w-fit cursor-default rounded-md py-1 text-muted-foreground hover:text-foreground">
        {t(($) => {
          return $.remoteControlSetup.optionalName;
        })}
      </summary>
      <div className="mt-3 grid gap-2">
        <input type="hidden" name="displayName" />
        <Input
          name="connectionLabel"
          aria-label={t(($) => {
            return $.remoteControlSetup.name;
          })}
          aria-describedby="ssh-connection-name-help"
          placeholder={
            setup?.address ||
            t(($) => {
              return $.remoteControlSetup.namePlaceholder;
            })
          }
          pattern=".*\S.*"
          maxLength={SSH_DISPLAY_NAME_MAX_LENGTH}
        />
        <p id="ssh-connection-name-help" className="text-muted-foreground">
          {t(($) => {
            return $.remoteControlSetup.automaticNameHelp;
          })}
        </p>
      </div>
    </details>
  );
}

function GuidedSshAdvancedFields({
  initialPort,
  disabled,
}: {
  readonly initialPort?: string;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshConnectionModeEditor$);
  const fixedPort =
    editor.mode === "cloudflare_access" || editor.mode === "tailscale_ssh";
  return (
    <details>
      <summary className="w-fit cursor-default rounded-md py-1 text-sm text-muted-foreground hover:text-foreground">
        {t(($) => {
          return $.remoteControlSetup.more;
        })}
      </summary>
      <div className="mt-4 grid gap-4">
        <label className="grid gap-2">
          {t(($) => {
            return $.ssh.port;
          })}
          <Input
            name="port"
            type="number"
            min={1}
            max={65_535}
            required
            disabled={disabled || fixedPort}
            defaultValue={initialPort ?? "22"}
          />
        </label>
      </div>
    </details>
  );
}

function EndpointFields({
  connection,
  disabled,
}: {
  readonly connection: SshConnectionResponse | null;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshConnectionModeEditor$);
  const protectedHost = editor.mode === "cloudflare_access";
  return (
    <fieldset className="grid min-w-0 gap-4">
      <SshConnectionType disabled={disabled} />
      <div
        className={
          protectedHost
            ? "grid gap-4"
            : "grid gap-4 sm:grid-cols-[minmax(0,1fr)_6rem]"
        }
      >
        <label className="grid gap-2">
          {t(($) => {
            return protectedHost
              ? $.ssh.cloudflare.publishedHost
              : editor.mode === "tailscale" || editor.mode === "tailscale_ssh"
                ? $.tailscale.peer
                : $.ssh.host;
          })}
          <Input
            name="host"
            placeholder={t(($) => {
              return $.ssh.placeholders.host;
            })}
            required
            pattern=".*\S.*"
            maxLength={SSH_HOST_MAX_LENGTH}
            defaultValue={connection?.host}
          />
        </label>
        <label
          hidden={protectedHost || editor.mode === "tailscale_ssh"}
          className={
            protectedHost || editor.mode === "tailscale_ssh"
              ? "hidden"
              : "grid gap-2"
          }
        >
          {t(($) => {
            return $.ssh.port;
          })}
          <Input
            name="port"
            disabled={protectedHost || editor.mode === "tailscale_ssh"}
            type="number"
            className="[appearance:textfield] [&::-webkit-inner-spin-button]:appearance-none [&::-webkit-outer-spin-button]:appearance-none"
            required
            min={1}
            max={65_535}
            defaultValue={
              connection &&
              (!("transport" in connection) ||
                connection.transport.type === "tailscale")
                ? connection.port
                : 22
            }
          />
        </label>
        {editor.mode === "tailscale_ssh" && (
          <label className="grid gap-2">
            {t(($) => {
              return $.ssh.port;
            })}
            <Input value="22" disabled />
          </label>
        )}
      </div>
    </fieldset>
  );
}

function PrivateKeyFields({
  optional = false,
  standalone = false,
}: { readonly optional?: boolean; readonly standalone?: boolean } = {}) {
  const prefix = standalone ? "saved-ssh" : "ssh";
  const { t } = useTranslation();
  const [result, importFile] = useLoadableSet(
    standalone
      ? savedLoginPrivateKeyReader.importSshPrivateKeyFile$
      : importSshPrivateKeyFile$,
  );
  const mountPrivateKey = useSet(
    standalone
      ? savedLoginPrivateKeyReader.mountSshPrivateKey$
      : mountSshPrivateKey$,
  );
  const signal = useGet(pageSignal$);
  return (
    <>
      <div className="grid gap-2">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1">
            <label htmlFor={`${prefix}-private-key`}>
              {t(($) => {
                return $.ssh.privateKey;
              })}
            </label>
            <SshPrivateKeyHelp />
          </div>
          <label
            className={cn(
              buttonVariants({ variant: "outline", size: "sm" }),
              "has-[:disabled]:pointer-events-none has-[:disabled]:opacity-50 has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-ring has-[:focus-visible]:ring-offset-2",
            )}
          >
            {t(($) => {
              return $.ssh.chooseFile;
            })}
            <input
              id={`${prefix}-private-key-file`}
              type="file"
              className="sr-only"
              aria-label={t(($) => {
                return $.ssh.choosePrivateKeyFile;
              })}
              onChange={(event) => {
                detach(
                  importFile(event.currentTarget, signal),
                  Reason.DomCallback,
                );
              }}
            />
          </label>
        </div>
        <Textarea
          id={`${prefix}-private-key`}
          aria-describedby={`${prefix}-private-key-help`}
          ref={mountPrivateKey}
          name="privateKey"
          placeholder={t(($) => {
            return $.ssh.placeholders.privateKey;
          })}
          required={!optional}
          maxLength={SSH_PRIVATE_KEY_MAX_LENGTH}
          autoComplete="off"
          spellCheck={false}
          onInput={() => {
            detach(importFile(null, signal), Reason.DomCallback);
          }}
        />
        <p
          id={`${prefix}-private-key-help`}
          className="text-sm text-muted-foreground"
        >
          {t(($) => {
            return $.remoteControlSetup.sshPrivateKeyHelp;
          })}
        </p>
        {result.state === "loading" && (
          <p role="status" className="text-sm text-muted-foreground">
            {t(($) => {
              return $.ssh.fileReading;
            })}
          </p>
        )}
        {((result.state === "hasData" && result.data !== null) ||
          result.state === "hasError") && (
          <p role="alert" className="text-sm text-destructive">
            {result.state === "hasData" && result.data === "size"
              ? t(($) => {
                  return $.ssh.fileSizeError;
                })
              : t(($) => {
                  return $.ssh.fileReadError;
                })}
          </p>
        )}
      </div>
      <div className="grid gap-2">
        <label htmlFor={`${prefix}-passphrase`}>
          {t(($) => {
            return $.ssh.passphrase;
          })}
        </label>
        <RemoteSecretInput
          id={`${prefix}-passphrase`}
          name="passphrase"
          placeholder={t(($) => {
            return $.ssh.placeholders.passphrase;
          })}
          maxLength={SSH_PASSPHRASE_MAX_LENGTH}
          autoComplete="new-password"
        />
      </div>
    </>
  );
}

function GuidedSshAuthenticationMethod({
  disabled,
}: {
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshCredentialEditor$);
  const chooseMethod = useSet(chooseSshAuthMethod$);
  return (
    <SegmentControl
      aria-label={t(($) => {
        return $.remoteControlSetup.sshLoginMethod;
      })}
      value={editor.method}
      onValueChange={chooseMethod}
      disabled={disabled}
      className="max-w-full justify-self-start"
    >
      <SegmentControlItem value="password">
        <LockKeyhole aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.usePassword;
        })}
      </SegmentControlItem>
      <SegmentControlItem value="private_key">
        <KeyRound aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.useSshKey;
        })}
      </SegmentControlItem>
    </SegmentControl>
  );
}

function SshAuthenticationFields({
  credential,
  disabled,
  connectionLogin,
  guided,
  standalone = false,
}: {
  readonly credential: SshCredentialResponse | null;
  readonly disabled: boolean;
  readonly connectionLogin: boolean;
  readonly guided: boolean;
  readonly standalone?: boolean;
}) {
  const { t } = useTranslation();
  const prefix = standalone ? "saved-ssh" : "ssh";
  const editor = useGet<{ readonly method: string }>(
    standalone ? savedSshLoginEditor$ : sshCredentialEditor$,
  );
  const chooseMethod = useSet(
    standalone ? chooseSavedSshMethod$ : chooseSshAuthMethod$,
  );
  return (
    <>
      {!guided && (
        <div className="grid gap-2">
          <span id={`${prefix}-auth-method-label`}>
            {t(($) => {
              return $.ssh.credential.authentication;
            })}
          </span>
          <SegmentControl
            className="justify-self-start"
            disabled={disabled}
            aria-labelledby={`${prefix}-auth-method-label`}
            value={editor.method}
            onValueChange={chooseMethod}
          >
            <SegmentControlItem value="private_key">
              {t(($) => {
                return $.ssh.privateKey;
              })}
            </SegmentControlItem>
            <SegmentControlItem value="password">
              {t(($) => {
                return $.ssh.credential.password;
              })}
            </SegmentControlItem>
          </SegmentControl>
        </div>
      )}
      {editor.method === "password" ? (
        <div key="password" className="grid gap-2">
          <label
            htmlFor={`${prefix}-password`}
            className={guided ? "flex min-h-7 items-center" : undefined}
          >
            {t(($) => {
              return $.ssh.credential.password;
            })}
          </label>
          <RemoteSecretInput
            id={`${prefix}-password`}
            name="password"
            placeholder={
              connectionLogin &&
              credential &&
              editor.method === credential.authMethod
                ? t(($) => {
                    return $.remoteControlSetup.keepSavedSecret;
                  })
                : t(($) => {
                    return guided
                      ? $.remoteControlSetup.passwordPlaceholder
                      : $.ssh.placeholders.password;
                  })
            }
            aria-describedby={guided ? `${prefix}-password-help` : undefined}
            required={
              !credential ||
              !connectionLogin ||
              editor.method !== credential.authMethod
            }
            maxLength={SSH_PASSWORD_MAX_LENGTH}
            autoComplete="new-password"
          />
          {guided && (
            <p
              id={`${prefix}-password-help`}
              className="text-sm leading-relaxed text-muted-foreground"
            >
              {t(($) => {
                return $.remoteControlSetup.passwordHelp;
              })}
            </p>
          )}
        </div>
      ) : (
        <PrivateKeyFields
          key="private-key"
          standalone={standalone}
          optional={
            !!credential &&
            connectionLogin &&
            editor.method === credential.authMethod
          }
        />
      )}
    </>
  );
}

function SshAuthenticationReplacement({
  disabled,
}: {
  readonly disabled: boolean;
}) {
  const editor = useGet(sshCredentialEditor$);
  const replace = useSet(replaceSshAuthentication$);
  return (
    <RemoteCredentialReplacement
      checked={editor.replace}
      disabled={disabled}
      onCheckedChange={replace}
    />
  );
}

function CredentialFields({
  credential,
  disabled,
  connectionLogin = false,
  standalone = false,
}: {
  readonly credential: SshCredentialResponse | null;
  readonly disabled: boolean;
  readonly connectionLogin?: boolean;
  readonly standalone?: boolean;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshCredentialEditor$);
  const setup = useGet(remoteSetup$);
  const guided = !standalone && (connectionLogin || setup !== null);
  const usernameId = standalone ? "saved-ssh-username" : "ssh-login-username";
  return (
    <>
      {guided ? (
        <input
          type="hidden"
          name="credentialName"
          defaultValue={credential?.name ?? ""}
        />
      ) : (
        <label className="grid gap-2">
          {t(($) => {
            return $.ssh.credential.name;
          })}
          <Input
            name="credentialName"
            placeholder={t(($) => {
              return $.ssh.placeholders.credentialName;
            })}
            required
            pattern=".*\S.*"
            maxLength={SSH_DISPLAY_NAME_MAX_LENGTH}
            defaultValue={credential?.name}
          />
        </label>
      )}
      {guided && !connectionLogin && (!credential || editor.replace) && (
        <GuidedSshAuthenticationMethod disabled={disabled} />
      )}
      <div className="grid gap-2">
        <div className="flex min-h-7 items-center gap-1">
          <label htmlFor={usernameId}>
            {t(($) => {
              return $.ssh.username;
            })}
          </label>
          <RemoteUsernameHelp />
        </div>
        <Input
          id={usernameId}
          name="username"
          placeholder={t(($) => {
            return $.ssh.placeholders.username;
          })}
          required
          pattern=".*\S.*"
          maxLength={SSH_USERNAME_MAX_LENGTH}
          defaultValue={credential?.username}
        />
      </div>
      {credential && !connectionLogin && (
        <SshAuthenticationReplacement disabled={disabled} />
      )}
      {(!credential || editor.replace || connectionLogin) && (
        <SshAuthenticationFields
          credential={credential}
          disabled={disabled}
          connectionLogin={connectionLogin}
          guided={guided}
          standalone={standalone}
        />
      )}
    </>
  );
}

function useSshCredentialSelection() {
  const credentials = useLoadable(sshCredentials$);
  const editor = useGet(sshCredentialEditor$);
  const dialog = useLastResolved(sshDialog$);
  const sessionKey = useGet(authenticatedSessionKey$);
  const login =
    dialog?.sessionKey === sessionKey &&
    dialog?.kind === "edit" &&
    dialog.loginCredential?.id === editor.selection
      ? dialog.loginCredential
      : null;
  return { credentials, editor, login };
}

function SshSavedLoginPicker({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const credentials = useLastLoadable(sshCredentials$);
  const choose = useSet(chooseSshCredential$);
  if (credentials.state === "loading") {
    return (
      <LoadingSkeleton
        variant="text"
        className="min-w-0 max-w-28 flex-1 w-auto"
        label={t(($) => {
          return $.ssh.credential.loading;
        })}
      />
    );
  }
  return (
    <RemoteLoginPicker
      protocol="ssh"
      disabled={
        disabled || credentials.state !== "hasData" || credentials.data === null
      }
      createFields={
        <CredentialFields credential={null} disabled={false} standalone />
      }
      choose={(value) => {
        choose(value);
      }}
      items={(credentials.state === "hasData"
        ? (credentials.data ?? [])
        : []
      ).map((credential) => {
        return {
          credential,
          label:
            credential.hosts
              .map((host) => {
                return host.displayName;
              })
              .join(", ") || credential.name,
          description: `${credential.username} · ${t(($) => {
            return credential.authMethod === "password"
              ? $.ssh.credential.password
              : $.ssh.privateKey;
          })}`,
        };
      })}
    />
  );
}

function missingSshCredential({
  credentials,
  editor,
}: Pick<
  ReturnType<typeof useSshCredentialSelection>,
  "credentials" | "editor"
>) {
  return (
    credentials.state === "hasData" &&
    credentials.data &&
    editor.selection &&
    editor.selection !== "new" &&
    !credentials.data.some((credential) => {
      return credential.id === editor.selection;
    })
  );
}

function SshSelectedLogin({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const credentials = useLoadable(sshCredentials$);
  const editor = useGet(sshCredentialEditor$);
  const choose = useSet(chooseSshCredential$);
  const selectedCredential =
    credentials.state === "hasData"
      ? credentials.data?.find((credential) => {
          return credential.id === editor.selection;
        })
      : undefined;
  return (
    <RemoteSelectedLogin
      disabled={disabled}
      label={
        selectedCredential?.hosts
          .map((host) => {
            return host.displayName;
          })
          .join(", ") || selectedCredential?.name
      }
      description={
        selectedCredential &&
        `${selectedCredential.username} · ${t(($) => {
          return selectedCredential.authMethod === "password"
            ? $.ssh.credential.password
            : $.ssh.privateKey;
        })}`
      }
      chooseNew={() => {
        choose("new");
      }}
    />
  );
}

function CredentialSelection({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const { credentials, editor, login } = useSshCredentialSelection();
  return (
    <fieldset
      className="grid min-w-0 gap-5"
      aria-labelledby="ssh-login-heading"
    >
      <h3 id="ssh-login-heading" className="text-base font-semibold">
        {t(($) => {
          return $.remoteControlSetup.loginHeading;
        })}
      </h3>
      <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
        {(login || editor.selection === "new") && (
          <GuidedSshAuthenticationMethod disabled={disabled} />
        )}
        <SshSavedLoginPicker disabled={disabled} />
      </div>
      <div
        hidden={
          credentials.state === "loading" ||
          (credentials.state === "hasData" && credentials.data !== null)
        }
        className="grid gap-2"
      >
        {credentials.state === "hasError" ? (
          <SshLoadError />
        ) : credentials.state === "hasData" && !credentials.data ? (
          <p>
            {t(($) => {
              return $.ssh.unavailable;
            })}
          </p>
        ) : null}
      </div>
      {missingSshCredential({ credentials, editor }) && (
        <p role="alert">
          {t(($) => {
            return $.ssh.errors.credentialUnavailable;
          })}
        </p>
      )}
      {login && (
        <CredentialFields
          credential={login}
          disabled={disabled}
          connectionLogin
        />
      )}
      {editor.selection && editor.selection !== "new" && !login && (
        <SshSelectedLogin disabled={disabled} />
      )}
      {editor.selection === "new" && (
        <div className="grid gap-4">
          <CredentialFields
            credential={null}
            disabled={disabled}
            connectionLogin
          />
        </div>
      )}
    </fieldset>
  );
}

function CredentialImpact({
  credential,
}: {
  readonly credential: SshCredentialResponse;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-2 rounded-xl bg-nested-fill p-4 text-sm text-muted-foreground">
      <p>
        {credential.hosts.length === 0
          ? t(($) => {
              return $.ssh.credential.unused;
            })
          : t(
              ($) => {
                return $.ssh.credential.sharedHelp;
              },
              {
                count: credential.hosts.length,
              },
            )}
      </p>
      {credential.hosts.length > 0 && (
        <ul className="grid list-disc gap-1 pl-5 leading-6 marker:text-muted-foreground">
          {credential.hosts.map((host) => {
            return <li key={host.id}>{host.displayName}</li>;
          })}
        </ul>
      )}
    </div>
  );
}

function SshConflictNotice() {
  const { t } = useTranslation();
  const conflict = useGet(sshConflict$);
  if (!conflict) {
    return null;
  }
  return (
    <p role="alert" className="text-sm text-destructive">
      {localizedSshError(conflict) ??
        t(($) => {
          return $.ssh.errors.failed;
        })}
    </p>
  );
}

function useCreateDialogCopy() {
  const { t } = useTranslation();
  const editor = useGet(sshConnectionModeEditor$);
  const setup = useGet(remoteSetup$);
  const existingTailscale =
    editor.mode === "tailscale" || editor.mode === "tailscale_ssh";
  return {
    title: t(($) => {
      return editor.mode === "direct" || existingTailscale
        ? $.remoteControlSetup.directTitle
        : $.remoteControlSetup.loginTitle;
    }),
    description: t(($) => {
      return setup?.fromComputer
        ? $.remoteComputerSetup.sshReady
        : existingTailscale
          ? $.remoteControlSetup.tailscaleDescription
          : editor.mode === "direct"
            ? $.remoteControlSetup.directDescription
            : $.remoteControlSetup.loginDescription;
    }),
  };
}

function useDialogCopy(dialog: SshDialogState | null, inline: boolean) {
  const { t } = useTranslation();
  const createCopy = useCreateDialogCopy();
  if (inline && dialog?.kind === "edit") {
    return {
      title: t(($) => {
        return $.remoteControlSetup.editConnection;
      }),
      description: `${dialog.connection?.displayName ?? ""} · ${t(($) => {
        return $.ssh.label;
      })}`,
    };
  }
  if (inline && dialog?.kind === "create") {
    return createCopy;
  }
  switch (dialog?.kind) {
    case "create": {
      return {
        title: t(($) => {
          return $.ssh.add;
        }),
        description: null,
      };
    }
    case "edit": {
      return {
        title: t(($) => {
          return $.ssh.edit;
        }),
        description: t(($) => {
          return $.ssh.editHelp;
        }),
      };
    }
    case "delete": {
      return {
        title: t(($) => {
          return $.remoteControlSetup.deleteConnection;
        }),
        description: t(($) => {
          return dialog.connection && !("credentialId" in dialog.connection)
            ? $.ssh.tailscale.deleteHelp
            : $.ssh.deleteHelp;
        }),
      };
    }
    case "reset": {
      return {
        title: t(($) => {
          return $.ssh.reset;
        }),
        description: t(($) => {
          return $.ssh.resetHelp;
        }),
      };
    }
    case "create-credential": {
      return {
        title: t(($) => {
          return $.ssh.credential.add;
        }),
        description: null,
      };
    }
    case "edit-credential": {
      return {
        title: t(($) => {
          return $.ssh.credential.edit;
        }),
        description: null,
      };
    }
    case "delete-credential": {
      return {
        title: t(($) => {
          return $.ssh.credential.delete;
        }),
        description: t(($) => {
          return $.ssh.credential.deleteHelp;
        }),
      };
    }
    case undefined: {
      return { title: "", description: null };
    }
  }
}

interface SshFormProps {
  readonly dialog: SshDialogState;
  readonly saveAction: typeof saveSsh$;
  readonly inline?: boolean;
  readonly onCancel?: () => void;
  readonly initialHost?: string;
  readonly initialPort?: string;
}

function SshSaveNotice() {
  const { t } = useTranslation();
  const uncertain = useGet(sshSaveUncertain$);
  const message = useGet(sshSaveMessage$);
  if (!uncertain && !message) {
    return null;
  }
  return (
    <p role="alert" className="text-sm text-muted-foreground">
      {uncertain
        ? t(($) => {
            return $.ssh.saveRecovery.uncertain;
          })
        : (localizedSshError(message ?? "") ??
          t(($) => {
            return $.ssh.errors.invalidInput;
          }))}
    </p>
  );
}

function hasResourceSelection(
  resources: readonly { readonly id: string }[] | null,
  selection: string | null,
) {
  return (
    resources !== null &&
    resources.some((resource) => {
      return resource.id === selection;
    })
  );
}

function useTailscaleSelectionBlocked(
  hostEditor: boolean,
  mode: SshConnectionMode,
  configId: string | null,
) {
  const configs = useLoadable(tailscaleConfigs$);
  return (
    hostEditor &&
    (mode === "tailscale" || mode === "tailscale_ssh") &&
    (configs.state !== "hasData" ||
      !hasResourceSelection(configs.data, configId))
  );
}

function useSshHostSaveBlocked(dialog: SshDialogState, isSaving: boolean) {
  const configs = useLoadable(cloudflareAccessConfigs$);
  const connectionEditor = useGet(sshConnectionModeEditor$);
  const conflict = useGet(sshConflict$);
  const credentials = useLoadable(sshCredentials$);
  const credentialEditor = useGet(sshCredentialEditor$);
  const hostEditor = dialog.kind === "create" || dialog.kind === "edit";
  const invalidTailscale = useTailscaleSelectionBlocked(
    hostEditor,
    connectionEditor.mode,
    connectionEditor.tailscaleConfigId,
  );
  const unavailableProtectedHost =
    dialog.connection !== null &&
    "transport" in dialog.connection &&
    dialog.connection.transport.type === "cloudflare_access" &&
    "configId" in dialog.connection.transport &&
    configs.state === "hasData" &&
    configs.data === null;
  const invalidAccess =
    hostEditor &&
    connectionEditor.mode === "cloudflare_access" &&
    (configs.state !== "hasData" ||
      !hasResourceSelection(configs.data, connectionEditor.configId));
  const invalidCredential =
    hostEditor &&
    connectionEditor.mode !== "tailscale_ssh" &&
    (credentials.state !== "hasData" ||
      credentials.data === null ||
      (credentialEditor.selection !== "new" &&
        !hasResourceSelection(credentials.data, credentialEditor.selection)));
  return (
    isSaving ||
    unavailableProtectedHost ||
    invalidAccess ||
    invalidTailscale ||
    invalidCredential ||
    !!conflict
  );
}

function TailscaleSshLogin({
  connection,
  active,
  disabled,
}: {
  readonly connection: SshConnectionResponse | null;
  readonly active: boolean;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  return (
    <fieldset
      hidden={!active}
      disabled={disabled || !active}
      className={active ? "grid gap-2" : "hidden"}
    >
      <div className="grid gap-2">
        <div className="flex items-center justify-between gap-2">
          <label htmlFor="tailscale-ssh-login-username">
            {t(($) => {
              return $.ssh.tailscale.username;
            })}
          </label>
          <RemoteUsernameHelp />
        </div>
        <Input
          id="tailscale-ssh-login-username"
          name="tailscaleSshUsername"
          disabled={disabled || !active}
          required
          pattern=".*\S.*"
          maxLength={SSH_USERNAME_MAX_LENGTH}
          defaultValue={connection?.username}
          placeholder="ubuntu"
        />
      </div>
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.ssh.tailscale.sshHelp;
        })}
      </p>
      <a
        href="https://tailscale.com/docs/features/tailscale-ssh"
        target="_blank"
        rel="noopener noreferrer"
        className="inline-flex w-fit items-center gap-1 text-sm text-link underline underline-offset-4 hover:text-link-hover"
      >
        {t(($) => {
          return $.ssh.tailscale.sshDocs;
        })}
        <ExternalLink size={12} aria-hidden />
      </a>
    </fieldset>
  );
}

function SshRebindNotice({
  connection,
}: {
  readonly connection: SshConnectionResponse | null;
}) {
  const { t } = useTranslation();
  return (
    <>
      {connection &&
        "transport" in connection &&
        "needsRebind" in connection.transport && (
          <p
            role="alert"
            className="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900"
          >
            {t(($) => {
              return connection &&
                "transport" in connection &&
                (connection.transport.type === "tailscale" ||
                  connection.transport.type === "tailscale_ssh")
                ? $.tailscale.rebindHelp
                : $.ssh.cloudflare.rebindHelp;
            })}
          </p>
        )}
    </>
  );
}
function SshSetupNetwork({ disabled }: { readonly disabled: boolean }) {
  const setup = useGet(remoteSetup$);
  return setup?.fromComputer ? (
    <ComputerNetworkSummary />
  ) : (
    <RemoteConnectionNetwork disabled={disabled} />
  );
}

function SshHostFields({
  dialog,
  initialHost,
  initialPort,
  fieldsDisabled,
}: {
  readonly dialog: SshDialogState;
  readonly initialHost?: string;
  readonly initialPort?: string;
  readonly fieldsDisabled: boolean;
}) {
  const { t } = useTranslation();
  const connectionEditor = useGet(sshConnectionModeEditor$);
  const tailscale =
    connectionEditor.mode === "tailscale" ||
    connectionEditor.mode === "tailscale_ssh";
  return (
    <>
      <SshRebindNotice connection={dialog.connection} />
      {dialog.kind === "edit" ? (
        <>
          <SshConnectionName connection={dialog.connection} />
          <details className="border-t border-divider pt-4">
            <summary className="cursor-default text-sm font-medium">
              {t(($) => {
                return $.remoteControlSetup.connectionSettings;
              })}
            </summary>
            <div className="mt-4 grid gap-4">
              <EndpointFields
                connection={dialog.connection}
                disabled={fieldsDisabled}
              />
              {connectionEditor.mode === "cloudflare_access" && (
                <AccessSelection disabled={fieldsDisabled} />
              )}
              {tailscale && <TailscaleSelection disabled={fieldsDisabled} />}
            </div>
          </details>
          {connectionEditor.mode === "tailscale_ssh" && (
            <h2 className="text-base font-medium">
              {t(($) => {
                return $.remoteControlSetup.loginHeading;
              })}
            </h2>
          )}
        </>
      ) : (
        <div className="grid min-w-0 gap-5">
          <h3 className="text-base font-semibold">
            {t(($) => {
              return $.remoteControlSetup.deviceHeading;
            })}
          </h3>
          <SshSetupNetwork disabled={fieldsDisabled} />
          <GuidedSshEndpointFields initialHost={initialHost} />
          <GuidedSshConnectionName />
        </div>
      )}
      <TailscaleSshLogin
        connection={dialog.connection}
        active={connectionEditor.mode === "tailscale_ssh"}
        disabled={fieldsDisabled}
      />
      <fieldset
        hidden={connectionEditor.mode === "tailscale_ssh"}
        disabled={connectionEditor.mode === "tailscale_ssh"}
        className={
          connectionEditor.mode === "tailscale_ssh"
            ? "hidden"
            : "grid min-w-0 gap-4"
        }
      >
        <CredentialSelection
          disabled={fieldsDisabled || connectionEditor.mode === "tailscale_ssh"}
        />
      </fieldset>
      {dialog.kind === "create" && (
        <GuidedSshAdvancedFields
          initialPort={initialPort}
          disabled={fieldsDisabled}
        />
      )}
    </>
  );
}

function useSshFormSubmission(
  dialog: SshDialogState,
  saveAction: typeof saveSsh$,
  inline: boolean,
) {
  const { t } = useTranslation();
  const { title } = useDialogCopy(dialog, inline);
  const [saving, save] = useLoadableSet(saveAction);
  const isSaving = saving.state === "loading";
  const uncertain = useGet(sshSaveUncertain$);
  const credentialEditor = useGet(sshCredentialEditor$);
  const connectionEditor = useGet(sshConnectionModeEditor$);
  const confirmLogin = useSet(requestRemoteLoginSave$);
  const signal = useGet(pageSignal$);
  const blocked = useSshHostSaveBlocked(dialog, isSaving);
  const destructive = ["delete", "reset", "delete-credential"].includes(
    dialog.kind,
  );
  return {
    isSaving,
    uncertain,
    destructive,
    submitDisabled: isSaving || uncertain || blocked,
    submitLabel: isSaving
      ? t(($) => {
          return $.connectors.actions.saving;
        })
      : destructive
        ? title
        : t(($) => {
            return inline && dialog.kind === "create"
              ? $.remoteControlSetup.add
              : $.ssh.save;
          }),
    submit(form: HTMLFormElement) {
      if (isSaving || uncertain || blocked) {
        return;
      }
      if (
        dialog.kind === "edit" &&
        dialog.loginCredential &&
        credentialEditor.selection === dialog.loginCredential.id &&
        connectionEditor.mode !== "tailscale_ssh" &&
        !confirmLogin(
          "ssh",
          dialog.loginCredential.hosts,
          sshLoginPatch(
            form,
            dialog.loginCredential,
            credentialEditor.method,
          ) !== null,
        )
      ) {
        return;
      }
      // Keep sensitive input only in this form, never in ccstate or caches.
      detach(save(form, signal), Reason.DomCallback);
    },
  };
}

function SshHostForm({
  dialog,
  saveAction,
  inline = false,
  onCancel,
  initialHost,
  initialPort,
}: SshFormProps) {
  const { t } = useTranslation();
  const {
    isSaving,
    uncertain,
    destructive,
    submitDisabled,
    submitLabel,
    submit,
  } = useSshFormSubmission(dialog, saveAction, inline);
  const close = useSet(closeSshDialog$);
  const fieldsDisabled = isSaving || uncertain;
  const mountForm = useSet(mountSshForm$);
  const { title, description } = useDialogCopy(dialog, inline);
  const hostEditor = dialog.kind === "create" || dialog.kind === "edit";
  return (
    <RemoteEditorFrame
      wide={inline}
      title={title}
      description={description}
      busy={isSaving}
      onClose={onCancel ?? close}
    >
      {inline && dialog.kind === "create" && (
        <RemoteSetupNavigation disabled={isSaving} />
      )}
      <form
        ref={mountForm}
        id="remote-ssh-edit-form"
        className="flex min-h-0 min-w-0 flex-col gap-4"
        autoComplete="off"
        aria-busy={isSaving}
        onSubmit={(event) => {
          event.preventDefault();
          submit(event.currentTarget);
        }}
      >
        <DialogBody className="-m-1 grid gap-4 p-1">
          {!destructive && (
            <fieldset
              disabled={fieldsDisabled}
              className={
                hostEditor ? "grid min-w-0 gap-6" : "grid min-w-0 gap-5"
              }
            >
              {hostEditor ? (
                <SshHostFields
                  dialog={dialog}
                  initialHost={initialHost}
                  initialPort={initialPort}
                  fieldsDisabled={fieldsDisabled}
                />
              ) : (
                <CredentialFields
                  credential={dialog.credential}
                  disabled={fieldsDisabled}
                />
              )}
            </fieldset>
          )}
          {dialog.credential && (
            <CredentialImpact credential={dialog.credential} />
          )}
          <SshConflictNotice />
          {!isSaving && <SshSaveNotice />}
          {dialog.connectionSaved && (
            <p role="alert" className="text-sm text-muted-foreground">
              {t(($) => {
                return $.remoteControlSetup.partialLoginSave;
              })}
            </p>
          )}
        </DialogBody>
        <RemoteFormFooter
          separated
          onCancel={
            !inline || dialog.kind === "edit" ? (onCancel ?? close) : undefined
          }
          cancelLabel={t(($) => {
            return $.ssh.cancel;
          })}
          cancelDisabled={isSaving}
          submitDisabled={submitDisabled}
          destructive={destructive}
          submitLabel={submitLabel}
        />
        <RemoteLoginConfirmation protocol="ssh" />
      </form>
    </RemoteEditorFrame>
  );
}

export function SshDialog({
  inline = false,
  saveAction = saveSsh$,
  onCancel,
  initialHost,
  initialPort,
}: {
  readonly inline?: boolean;
  readonly saveAction?: typeof saveSsh$;
  readonly onCancel?: () => void;
  readonly initialHost?: string;
  readonly initialPort?: string;
} = {}) {
  const lastDialog = useLastResolved(sshDialog$);
  const sessionKey = useGet(authenticatedSessionKey$);
  const dialog = lastDialog?.sessionKey === sessionKey ? lastDialog : null;
  if (!dialog) {
    return null;
  }
  return (
    <SshHostForm
      key={dialog.instanceId}
      dialog={dialog}
      saveAction={saveAction}
      inline={inline}
      onCancel={onCancel}
      initialHost={initialHost}
      initialPort={initialPort}
    />
  );
}

function HostKeyIdentity({
  connection,
}: {
  readonly connection: SshConnectionResponse;
}) {
  const { t } = useTranslation();
  return (
    <p className="break-all text-sm">
      {connection.learnedHostKey ? (
        <>
          {t(($) => {
            return $.ssh.fingerprint;
          })}
          : {connection.learnedHostKey.algorithm}{" "}
          <code>{connection.learnedHostKey.fingerprint}</code>
        </>
      ) : (
        t(($) => {
          return $.ssh.notLearned;
        })
      )}
    </p>
  );
}

function TailscaleHostLabel({
  configId,
}: {
  readonly configId: string | null;
}) {
  const { t } = useTranslation();
  const configs = useLoadable(tailscaleConfigs$);
  const config =
    configs.state === "hasData"
      ? configs.data?.find((value) => {
          return value.id === configId;
        })
      : null;
  return (
    <p className="text-sm text-muted-foreground">
      {config
        ? t(
            ($) => {
              return $.tailscale.protectedHost;
            },
            { name: config.name },
          )
        : t(($) => {
            return $.tailscale.title;
          })}
    </p>
  );
}

function useSshHostDetails(connection: SshConnectionResponse) {
  const configs = useLoadable(cloudflareAccessConfigs$);
  const transport = "transport" in connection ? connection.transport : null;
  const tailscale = usesTailscaleNetwork(connection);
  const configId = sshCloudflareConfigId(connection);
  const needsRebind =
    "transport" in connection && "needsRebind" in connection.transport;
  const unavailable =
    configId !== null && configs.state === "hasData" && configs.data === null;
  const config =
    configs.state === "hasData"
      ? configs.data?.find((value) => {
          return value.id === configId;
        })
      : null;
  return {
    transport,
    tailscale,
    configId,
    needsRebind,
    unavailable,
    config,
  };
}
function SshHostOverview({
  connection,
}: {
  readonly connection: SshConnectionResponse;
}) {
  const { t } = useTranslation();
  const { transport, tailscale, configId, needsRebind, config } =
    useSshHostDetails(connection);
  return (
    <>
      <RemoteConnectionSummary
        connection={connection}
        protocol="ssh"
        account={connection.username}
        route={
          tailscale ? (
            <TailscaleHostLabel
              configId={
                transport && "configId" in transport ? transport.configId : null
              }
            />
          ) : (
            (config?.name ??
            t(($) => {
              return configId
                ? $.cloudflareAccess.title
                : $.remoteControlSetup.direct;
            }))
          )
        }
      />
      {needsRebind ? (
        <p
          role="alert"
          className="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900"
        >
          {t(($) => {
            return tailscale
              ? $.tailscale.rebindAvailable
              : $.ssh.cloudflare.needsRebind;
          })}
        </p>
      ) : (
        <SshHostWarning
          connectionId={connection.id}
          generation={connection.generation}
          createdAt={connection.createdAt}
          tailscaleSsh={transport?.type === "tailscale_ssh"}
        />
      )}
    </>
  );
}

export function SshHostCard({
  connection,
}: {
  readonly connection: SshConnectionResponse;
}) {
  const { t } = useTranslation();
  const open = useSet(openSshDialog$);
  const signal = useGet(pageSignal$);
  const { unavailable } = useSshHostDetails(connection);
  return (
    <article className="grid gap-4">
      <SshHostOverview connection={connection} />
      <details className="border-t border-divider pt-4">
        <summary className="cursor-default text-sm text-muted-foreground">
          {t(($) => {
            return $.remoteControlSetup.securityAndPermissions;
          })}
        </summary>
        <div className="mt-3 grid gap-3">
          <HostKeyIdentity connection={connection} />
          <RemoteHostDefaultToggle
            protocol="ssh"
            connectionId={connection.id}
          />
        </div>
      </details>
      <div className="flex flex-wrap gap-2">
        <RemoteConnectionEditButton
          resource={{ kind: "ssh", connection }}
          disabled={unavailable}
        />
        <Button
          variant="outline"
          disabled={unavailable || !connection.learnedHostKey}
          onClick={() => {
            return detach(
              open("reset", connection, signal),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.ssh.reset;
          })}
        </Button>
        <Button
          variant="outline"
          disabled={unavailable}
          onClick={() => {
            return detach(
              open("delete", connection, signal),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.remoteControlSetup.deleteConnection;
          })}
        </Button>
      </div>
    </article>
  );
}

export function SshCredentials() {
  const sessionKey = useGet(authenticatedSessionKey$);
  return sessionKey ? <OwnerSshCredentials key={sessionKey} /> : null;
}

function OwnerSshCredentials() {
  const { t } = useTranslation();
  const credentials = useLastLoadable(sshCredentials$);
  const open = useSet(openSshCredentialDialog$);
  const signal = useGet(pageSignal$);
  if (credentials.state === "loading") {
    return (
      <LoadingSkeleton
        label={t(($) => {
          return $.ssh.credential.loading;
        })}
        variant="rows"
        count={2}
      />
    );
  }
  if (credentials.state === "hasError") {
    return <SshLoadError />;
  }
  if (!credentials.data) {
    return (
      <p>
        {t(($) => {
          return $.ssh.unavailable;
        })}
      </p>
    );
  }
  return (
    <div className="grid gap-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="text-sm text-muted-foreground">
          {t(
            ($) => {
              return $.ssh.credential.summary;
            },
            { count: credentials.data.length },
          )}
        </p>
        <Button
          variant="neutral"
          onClick={() => {
            return detach(
              open("create-credential", null, signal),
              Reason.DomCallback,
            );
          }}
        >
          <Plus size={16} aria-hidden="true" />
          {t(($) => {
            return $.ssh.credential.add;
          })}
        </Button>
      </div>
      {credentials.data.length === 0 && (
        <p className="rounded-xl border border-dashed p-8 text-center text-sm text-muted-foreground">
          {t(($) => {
            return $.ssh.credential.empty;
          })}
        </p>
      )}
      {credentials.data.map((credential) => {
        return (
          <RemoteCredentialCard
            key={credential.id}
            name={credential.name}
            username={credential.username}
            hosts={credential.hosts}
            method={
              credential.authMethod === "password"
                ? t(($) => {
                    return $.ssh.credential.password;
                  })
                : t(($) => {
                    return $.ssh.privateKey;
                  })
            }
            onEdit={() => {
              detach(
                open("edit-credential", credential, signal),
                Reason.DomCallback,
              );
            }}
            onDelete={() => {
              detach(
                open("delete-credential", credential, signal),
                Reason.DomCallback,
              );
            }}
          />
        );
      })}
    </div>
  );
}
