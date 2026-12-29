import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Input,
  IconButton,
} from "@okouai/ui";
import { CopyButton } from "@okouai/ui/components/ui/copy-button";
import { useGet, useSet } from "ccstate-react";
import { CircleCheck, Pencil } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { MacSettings } from "../../../../../lib/desktop-chat.ts";
import {
  applyMacSetting$,
  manageChromeProfile$,
  thisMac$,
  cancelChromeName$,
  editChromeName$,
  saveChromeName$,
  chromeNameDraft$,
  showChromeGuide$,
  chromeGuideProfiles$,
} from "../../../../../signals/desktop-computer.ts";

export function ChromeName({
  profile,
}: {
  readonly profile: MacSettings["profiles"][number];
}) {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  const draft = useGet(chromeNameDraft$);
  const edit = useSet(editChromeName$);
  const cancel = useSet(cancelChromeName$);
  const save = useSet(saveChromeName$);
  const manage = useSet(manageChromeProfile$);
  const { profileId, name } = profile;
  const label = t(
    ($) => {
      return $.thisMac.rename;
    },
    { profile: name },
  );
  if (draft?.profileId === profileId) {
    return (
      <form
        className="flex flex-wrap items-center gap-2"
        onSubmit={(event) => {
          event.preventDefault();
        }}
      >
        <Input
          autoFocus
          onFocus={(event) => {
            event.currentTarget.select();
          }}
          aria-label={label}
          className="min-w-28 flex-1"
          value={draft.name}
          onChange={(event) => {
            edit(profileId, event.target.value);
          }}
          onKeyDown={(event) => {
            if (
              event.nativeEvent.isComposing ||
              event.nativeEvent.keyCode === 229
            ) {
              if (event.key === "Enter") {
                event.preventDefault();
              }
              return;
            }
            if (event.key === "Escape") {
              event.preventDefault();
              event.stopPropagation();
              cancel();
            }
          }}
        />
        <Button variant="quiet" size="sm" type="button" onClick={cancel}>
          {t(($) => {
            return $.settings.shared.cancel;
          })}
        </Button>
        {/* Return activates this same submit button. The bridge verifies the
          trusted click while it is still being dispatched. */}
        <Button
          type="submit"
          size="sm"
          data-mac-setting="saveChromeName"
          data-mac-profile={profileId}
          disabled={mac?.busy || !draft.name.trim()}
          onClick={() => {
            save(profileId);
          }}
        >
          {t(($) => {
            return $.settings.shared.save;
          })}
        </Button>
      </form>
    );
  }
  return (
    <div className="flex items-center gap-2">
      <span className="truncate" title={name}>
        {name}
      </span>
      <IconButton
        className="size-7 shrink-0"
        aria-label={label}
        disabled={mac?.busy}
        onClick={() => {
          if (mac?.supportsInWindowSettings) {
            edit(profileId, name);
          } else {
            manage("renameProfile", profileId);
          }
        }}
      >
        <Pencil size={15} />
      </IconButton>
    </div>
  );
}

const extensionsPage = "chrome://extensions";

export function ChromeGuide({
  settings,
  busy,
}: {
  readonly settings: MacSettings;
  readonly busy: boolean;
}) {
  const { t } = useTranslation();
  const previous = useGet(chromeGuideProfiles$);
  const show = useSet(showChromeGuide$);
  const apply = useSet(applyMacSetting$);
  if (!previous) {
    return null;
  }
  const connected = settings.profiles.find((profile) => {
    return profile.compatible && !previous.includes(profile.profileId);
  });
  return (
    <Dialog open onOpenChange={show}>
      <DialogContent
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return previous.length
                ? $.thisMac.addProfile
                : $.thisMac.setUpChrome;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.thisMac.chromeHint;
            })}
          </DialogDescription>
        </DialogHeader>
        {connected ? (
          <div role="status" className="flex items-center gap-2 text-sm">
            <CircleCheck size={16} className="shrink-0 text-emerald-600" />
            <span className="truncate">{connected.name}</span>
            <span>
              {t(($) => {
                return $.thisMac.connected;
              })}
            </span>
          </div>
        ) : (
          <>
            <ol className="ml-5 list-decimal space-y-3 text-sm">
              <li>
                {t(($) => {
                  return $.thisMac.chromeOpen;
                })}
                <div className="mt-2 flex items-center justify-between gap-2 rounded-lg bg-muted px-3 py-1">
                  <code className="mac-window:select-all">
                    {extensionsPage}
                  </code>
                  <CopyButton text={extensionsPage} />
                </div>
              </li>
              <li>
                {t(($) => {
                  return $.thisMac.chromeDeveloper;
                })}
              </li>
              <li>
                {t(($) => {
                  return $.thisMac.chromeFolder;
                })}
              </li>
            </ol>
            <p className="text-sm text-muted-foreground" role="status">
              {settings.chromeNotice ??
                t(($) => {
                  return $.thisMac.chromeReload;
                })}
            </p>
          </>
        )}
        <DialogFooter>
          <DialogClose
            render={
              <Button variant={connected ? "default" : "outline"} size="sm">
                {t(($) => {
                  return $.settings.shared.close;
                })}
              </Button>
            }
          />
          {!connected && (
            <Button
              size="sm"
              data-mac-setting="revealChrome"
              disabled={busy}
              onClick={() => {
                apply({ action: "revealChrome" });
              }}
            >
              {t(($) => {
                return $.thisMac.showFolder;
              })}
            </Button>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
