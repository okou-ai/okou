import { remoteFormVersion } from "../../signals/remote-form-draft.ts";
import { requestRemoteLoginSave$ } from "../../signals/remote-login.ts";
import { sshCloudflareConfigId } from "../../signals/remote-resource-detail.ts";
import {
  RemoteSetupCaption,
  RemoteSetupNavigation,
} from "./remote-setup-navigation.tsx";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { RemoteSecretInput } from "./remote-secret-input.tsx";
import { RemoteCredentialReplacement } from "./remote-credential-card.tsx";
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
import {
  RemoteConnectionFooterActions,
  RemoteResourceConnectionMenu,
} from "./remote-device-connection-actions.tsx";
import { RemoteFormFooter } from "./remote-form-footer.tsx";
import {
  remoteDeviceDirectory$,
  selectedRemoteDeviceId$,
} from "../../signals/remote-devices.ts";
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
  sshConflict$,
  sshDialog$,
  openSshDialog$,
  closeSshDialog$,
  saveSsh$,
  sshSaveUncertain$,
  sshSaveMessage$,
  importSshPrivateKeyFile$,
  mountSshPrivateKey$,
  mountSshForm$,
  sshConnectionModeEditor$,
  sshEndpointDraftRoute$,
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
  RemoteDisclosure,
  RemoteEditorFrame,
  type RemoteSetupEntry,
  RemoteUsernameHelp,
} from "./remote-editor-frame.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import { AlertTriangle, ExternalLink, Upload } from "lucide-react";
import {
  Button,
  DialogBody,
  Input,
  Textarea,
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
import { RemoteRadioOptions } from "./remote-radio-options.tsx";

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
      <span
        id="ssh-connection-mode"
        className="text-sm font-medium text-foreground"
      >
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
      <span className="text-sm font-medium text-foreground">
        {t(($) => {
          return $.remoteControlSetup.name;
        })}
      </span>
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
      <span className="text-xs text-muted-foreground">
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
    <div className="grid gap-2">
      <div className="flex min-h-7 items-center gap-1">
        <label
          htmlFor="guided-ssh-host"
          className="text-sm font-medium text-foreground"
        >
          {t(($) => {
            return $.remoteControlSetup.address;
          })}
        </label>
        <RemoteAddressHelp route={editor.mode} />
      </div>
      <Input
        id="guided-ssh-host"
        aria-describedby={
          editor.mode === "direct" ? "guided-ssh-host-help" : undefined
        }
        name="host"
        value={setup?.address ?? initialHost ?? ""}
        onChange={(event) => {
          updateSetup({ address: event.currentTarget.value });
        }}
        required
        pattern=".*\S.*"
        maxLength={SSH_HOST_MAX_LENGTH}
      />
      {editor.mode === "direct" && (
        <p id="guided-ssh-host-help" className="text-xs text-muted-foreground">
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
    <RemoteDisclosure
      summary={t(($) => {
        return $.remoteControlSetup.optionalName;
      })}
      bodyClassName="gap-2"
    >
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
      <p
        id="ssh-connection-name-help"
        className="text-xs text-muted-foreground"
      >
        {t(($) => {
          return $.remoteControlSetup.automaticNameHelp;
        })}
      </p>
    </RemoteDisclosure>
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
    <RemoteDisclosure
      summary={t(($) => {
        return $.remoteControlSetup.more;
      })}
    >
      <label className="grid gap-2">
        <span className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.ssh.port;
          })}
        </span>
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
    </RemoteDisclosure>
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
          <span className="text-sm font-medium text-foreground">
            {t(($) => {
              return protectedHost
                ? $.ssh.cloudflare.publishedHost
                : editor.mode === "tailscale" || editor.mode === "tailscale_ssh"
                  ? $.tailscale.peer
                  : $.ssh.host;
            })}
          </span>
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
          <span className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.ssh.port;
            })}
          </span>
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
            <span className="text-sm font-medium text-foreground">
              {t(($) => {
                return $.ssh.port;
              })}
            </span>
            <Input value="22" disabled />
          </label>
        )}
      </div>
    </fieldset>
  );
}

function PrivateKeyFields({
  optional = false,
}: { readonly optional?: boolean } = {}) {
  const { t } = useTranslation();
  const [result, importFile] = useLoadableSet(importSshPrivateKeyFile$);
  const mountPrivateKey = useSet(mountSshPrivateKey$);
  const signal = useGet(pageSignal$);
  return (
    <>
      <div className="grid gap-2">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1">
            <label
              htmlFor="ssh-private-key"
              className="text-sm font-medium text-foreground"
            >
              {t(($) => {
                return $.ssh.privateKey;
              })}
            </label>
            <SshPrivateKeyHelp />
          </div>
          <label
            className={cn(
              buttonVariants({ variant: "quiet", size: "xs" }),
              "has-[:disabled]:pointer-events-none has-[:disabled]:opacity-50 has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-ring has-[:focus-visible]:ring-offset-2",
            )}
          >
            <Upload size={14} aria-hidden />
            {t(($) => {
              return $.ssh.chooseFile;
            })}
            <input
              id="ssh-private-key-file"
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
          id="ssh-private-key"
          aria-describedby="ssh-private-key-help"
          ref={mountPrivateKey}
          name="privateKey"
          className="resize-none font-mono text-xs placeholder:font-sans placeholder:text-sm"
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
        <p id="ssh-private-key-help" className="text-xs text-muted-foreground">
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
      <details
        onInvalidCapture={(event) => {
          event.currentTarget.open = true;
        }}
      >
        <summary className="w-fit cursor-default rounded-lg px-2 py-1 text-sm text-muted-foreground hover:bg-gray-50 hover:text-foreground">
          {t(($) => {
            return $.ssh.passphrase;
          })}
        </summary>
        <div className="pt-2">
          <RemoteSecretInput
            id="ssh-passphrase"
            name="passphrase"
            aria-label={t(($) => {
              return $.ssh.passphrase;
            })}
            placeholder={t(($) => {
              return $.ssh.placeholders.passphrase;
            })}
            maxLength={SSH_PASSPHRASE_MAX_LENGTH}
            autoComplete="new-password"
          />
        </div>
      </details>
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
    <RemoteRadioOptions
      ariaLabel={t(($) => {
        return $.remoteControlSetup.sshLoginMethod;
      })}
      value={editor.method}
      onValueChange={chooseMethod}
      disabled={disabled}
      options={[
        {
          value: "password",
          label: t(($) => {
            return $.remoteControlSetup.usePassword;
          }),
        },
        {
          value: "private_key",
          label: t(($) => {
            return $.remoteControlSetup.useSshKey;
          }),
        },
      ]}
    />
  );
}

function SshAuthenticationFields({
  credential,
  disabled,
  connectionLogin,
  guided,
}: {
  readonly credential: SshCredentialResponse | null;
  readonly disabled: boolean;
  readonly connectionLogin: boolean;
  readonly guided: boolean;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshCredentialEditor$);
  const chooseMethod = useSet(chooseSshAuthMethod$);
  return (
    <>
      {!guided && (
        <div className="grid gap-2">
          <span
            id="ssh-auth-method-label"
            className="text-sm font-medium text-foreground"
          >
            {t(($) => {
              return $.ssh.credential.authentication;
            })}
          </span>
          <RemoteRadioOptions
            disabled={disabled}
            ariaLabelledBy="ssh-auth-method-label"
            value={editor.method}
            onValueChange={chooseMethod}
            options={[
              {
                value: "private_key",
                label: t(($) => {
                  return $.ssh.privateKey;
                }),
              },
              {
                value: "password",
                label: t(($) => {
                  return $.ssh.credential.password;
                }),
              },
            ]}
          />
        </div>
      )}
      {editor.method === "password" ? (
        <div key="password" className="grid gap-2">
          <label
            htmlFor="ssh-password"
            className={cn(
              "text-sm font-medium text-foreground",
              guided && "flex min-h-7 items-center",
            )}
          >
            {t(($) => {
              return $.ssh.credential.password;
            })}
          </label>
          <RemoteSecretInput
            id="ssh-password"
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
            aria-describedby={guided ? "ssh-password-help" : undefined}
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
              id="ssh-password-help"
              className="text-xs leading-relaxed text-muted-foreground"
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

export function SshCredentialFields({
  credential,
  disabled,
  connectionLogin = false,
}: {
  readonly credential: SshCredentialResponse | null;
  readonly disabled: boolean;
  readonly connectionLogin?: boolean;
}) {
  const { t } = useTranslation();
  const editor = useGet(sshCredentialEditor$);
  const setup = useGet(remoteSetup$);
  const guided = connectionLogin || setup !== null;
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
          <span className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.ssh.credential.name;
            })}
          </span>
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
          <label
            htmlFor="ssh-login-username"
            className="text-sm font-medium text-foreground"
          >
            {t(($) => {
              return $.ssh.username;
            })}
          </label>
          <RemoteUsernameHelp />
        </div>
        <Input
          id="ssh-login-username"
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
      choose={(value) => {
        choose(value);
      }}
      items={(credentials.state === "hasData"
        ? (credentials.data ?? [])
        : []
      ).map((credential) => {
        return {
          value: credential.id,
          name: credential.name,
          hosts: credential.hosts
            .map((host) => {
              return host.displayName;
            })
            .join(", "),
          username: credential.username,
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
      className="grid min-w-0 gap-4"
      aria-labelledby="ssh-login-heading"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h3
          id="ssh-login-heading"
          className="text-sm font-semibold text-foreground"
        >
          {t(($) => {
            return $.remoteControlSetup.loginHeading;
          })}
        </h3>
        <SshSavedLoginPicker disabled={disabled} />
      </div>
      {(login || editor.selection === "new") && (
        <GuidedSshAuthenticationMethod disabled={disabled} />
      )}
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
        <SshCredentialFields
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
          <SshCredentialFields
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
    <div className="grid gap-2 rounded-xl border border-divider bg-gray-50 p-4 text-sm text-muted-foreground">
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
  const devices = useLastResolved(remoteDeviceDirectory$);
  if (inline && dialog?.kind === "edit" && dialog.connection) {
    const owner = devices?.find((device) => {
      return device.connections.some((connection) => {
        return (
          connection.kind === "ssh" && connection.id === dialog.connection?.id
        );
      });
    });
    const label = t(($) => {
      return $.ssh.label;
    });
    return {
      title: dialog.connection.displayName,
      description: owner ? `${label} · ${owner.displayName}` : label,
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
  readonly entry?: RemoteSetupEntry;
  readonly onCancel?: () => void;
  readonly onDismiss: () => void;
  readonly initialHost?: string;
  readonly initialPort?: string;
}

export function SshSaveNotice() {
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
        <div className="flex min-h-7 items-center gap-1">
          <label
            htmlFor="tailscale-ssh-login-username"
            className="text-sm font-medium text-foreground"
          >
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
          <div
            role="alert"
            className="flex items-start gap-2.5 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm leading-5 text-foreground"
          >
            <AlertTriangle
              size={15}
              className="mt-0.5 shrink-0 text-brand-text"
              aria-hidden
            />
            <span>
              {t(($) => {
                return connection &&
                  "transport" in connection &&
                  (connection.transport.type === "tailscale" ||
                    connection.transport.type === "tailscale_ssh")
                  ? $.tailscale.rebindHelp
                  : $.ssh.cloudflare.rebindHelp;
              })}
            </span>
          </div>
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

function SshEditExtras({
  connection,
}: {
  readonly connection: SshConnectionResponse;
}) {
  const { t } = useTranslation();
  return (
    <div className="border-t border-divider pt-4">
      <RemoteDisclosure
        summary={t(($) => {
          return $.remoteControlSetup.securityAndPermissions;
        })}
      >
        <HostKeyIdentity connection={connection} />
        <RemoteHostDefaultToggle protocol="ssh" connectionId={connection.id} />
      </RemoteDisclosure>
    </div>
  );
}

function SshInlineEditWarning({
  connection,
}: {
  readonly connection: SshConnectionResponse;
}) {
  const transport = "transport" in connection ? connection.transport : null;
  if (transport && "needsRebind" in transport) {
    return null;
  }
  return (
    <SshHostWarning
      connectionId={connection.id}
      generation={connection.generation}
      createdAt={connection.createdAt}
      tailscaleSsh={transport?.type === "tailscale_ssh"}
    />
  );
}

function SshHostFields({
  dialog,
  inline = false,
  initialHost,
  initialPort,
  fieldsDisabled,
}: {
  readonly dialog: SshDialogState;
  readonly inline?: boolean;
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
      {inline && dialog.kind === "edit" && dialog.connection && (
        <SshInlineEditWarning connection={dialog.connection} />
      )}
      {dialog.kind === "edit" ? (
        <>
          <SshConnectionName connection={dialog.connection} />
          <RemoteDisclosure
            summary={t(($) => {
              return $.remoteControlSetup.connectionSettings;
            })}
            summaryClassName="text-foreground"
          >
            <EndpointFields
              connection={dialog.connection}
              disabled={fieldsDisabled}
            />
            {connectionEditor.mode === "cloudflare_access" && (
              <AccessSelection disabled={fieldsDisabled} />
            )}
            {tailscale && <TailscaleSelection disabled={fieldsDisabled} />}
          </RemoteDisclosure>
          {connectionEditor.mode === "tailscale_ssh" && (
            <h2 className="border-t border-divider pt-4 text-sm font-semibold text-foreground">
              {t(($) => {
                return $.remoteControlSetup.loginHeading;
              })}
            </h2>
          )}
        </>
      ) : (
        <div className="grid min-w-0 gap-4">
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
            : "grid min-w-0 gap-4 border-t border-divider pt-5"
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
      {inline && dialog.kind === "edit" && dialog.connection && (
        <SshEditExtras connection={dialog.connection} />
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

function useSshWizardBack(dialog: SshDialogState, inline: boolean) {
  const setup = useGet(remoteSetup$);
  const selectedDeviceId = useGet(selectedRemoteDeviceId$);
  const directDeviceCreate =
    inline &&
    dialog.kind === "create" &&
    selectedDeviceId !== undefined &&
    !setup?.fromComputer &&
    !setup?.sourceNetwork;
  return inline && dialog.kind === "create" && !directDeviceCreate;
}

function SshFormLeadingAction({
  showWizardBack,
  inline,
  dialog,
  isSaving,
}: {
  readonly showWizardBack: boolean;
  readonly inline: boolean;
  readonly dialog: SshDialogState;
  readonly isSaving: boolean;
}) {
  if (showWizardBack) {
    return <RemoteSetupNavigation saving={isSaving} />;
  }
  if (inline && dialog.kind === "edit" && dialog.connection) {
    return (
      <RemoteConnectionFooterActions
        resource={{ kind: "ssh", connection: dialog.connection }}
        disabled={isSaving}
      />
    );
  }
  return null;
}

function SshHostForm({
  dialog,
  saveAction,
  inline = false,
  entry,
  onCancel,
  onDismiss,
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
  const dismiss = onCancel ?? close;
  const fieldsDisabled = isSaving || uncertain;
  const mountForm = useSet(mountSshForm$);
  const draftRoute = useGet(sshEndpointDraftRoute$);
  const { title, description } = useDialogCopy(dialog, inline);
  const hostEditor = dialog.kind === "create" || dialog.kind === "edit";
  const showWizardBack = useSshWizardBack(dialog, inline);
  const rememberDraftOnCancel =
    inline && (dialog.kind === "edit" || dialog.kind === "edit-credential");
  return (
    <RemoteEditorFrame
      wide={inline}
      formLayout
      entry={entry}
      title={title}
      description={
        inline && dialog.kind === "create" ? (
          <RemoteSetupCaption description={description} />
        ) : (
          description
        )
      }
      busy={isSaving}
      onClose={onDismiss}
    >
      <form
        ref={mountForm}
        id="remote-ssh-edit-form"
        data-draft-version={remoteFormVersion(dialog)}
        data-draft-route={draftRoute}
        hidden={Boolean(entry)}
        className={
          entry ? "hidden" : "flex min-h-0 min-w-0 flex-1 flex-col gap-4"
        }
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
                  inline={inline}
                  initialHost={initialHost}
                  initialPort={initialPort}
                  fieldsDisabled={fieldsDisabled}
                />
              ) : (
                <SshCredentialFields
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
          leading={
            <SshFormLeadingAction
              showWizardBack={showWizardBack}
              inline={inline}
              dialog={dialog}
              isSaving={isSaving}
            />
          }
          onCancel={showWizardBack ? undefined : dismiss}
          rememberDraftOnCancel={rememberDraftOnCancel}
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
  entry,
  saveAction = saveSsh$,
  onCancel,
  onDismiss,
  initialHost,
  initialPort,
}: {
  readonly inline?: boolean;
  readonly entry?: RemoteSetupEntry;
  readonly saveAction?: typeof saveSsh$;
  readonly onCancel?: () => void;
  readonly onDismiss?: () => void;
  readonly initialHost?: string;
  readonly initialPort?: string;
} = {}) {
  const close = useSet(closeSshDialog$);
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
      entry={entry}
      onCancel={onCancel}
      onDismiss={onDismiss ?? onCancel ?? close}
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
  const open = useSet(openSshDialog$);
  const signal = useGet(pageSignal$);
  const { unavailable } = useSshHostDetails(connection);
  return (
    <div className="grid justify-items-start gap-2">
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
      {connection.learnedHostKey && (
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={unavailable}
          aria-label={t(($) => {
            return $.ssh.reset;
          })}
          onClick={() => {
            detach(open("reset", connection, signal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.ssh.reset;
          })}
          …
        </Button>
      )}
    </div>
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
    configId !== null && (configs.state !== "hasData" || configs.data === null);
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
  const { transport, tailscale, configId, needsRebind, config, unavailable } =
    useSshHostDetails(connection);
  return (
    <>
      <RemoteConnectionSummary
        connection={connection}
        protocol="ssh"
        actions={
          <RemoteResourceConnectionMenu
            resource={{ kind: "ssh", connection }}
            disabled={unavailable}
          />
        }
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
        <div
          role="alert"
          className="flex items-start gap-2.5 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm leading-5 text-foreground"
        >
          <AlertTriangle
            size={15}
            className="mt-0.5 shrink-0 text-brand-text"
            aria-hidden
          />
          <span>
            {t(($) => {
              return tailscale
                ? $.tailscale.rebindAvailable
                : $.ssh.cloudflare.needsRebind;
            })}
          </span>
        </div>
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
  return (
    <article className="grid gap-4">
      <SshHostOverview connection={connection} />
      <RemoteDisclosure
        summary={t(($) => {
          return $.remoteControlSetup.securityAndPermissions;
        })}
      >
        <HostKeyIdentity connection={connection} />
        <RemoteHostDefaultToggle protocol="ssh" connectionId={connection.id} />
      </RemoteDisclosure>
    </article>
  );
}
