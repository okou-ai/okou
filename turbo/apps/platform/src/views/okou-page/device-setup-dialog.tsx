import {
  Button,
  type ButtonProps,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  ListGroup,
  ListRow,
  SegmentControl,
  SegmentControlItem,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Circle, CircleCheck, Loader2, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  closeDeviceSetup$,
  connectedComputer$,
  connectedComputerOnline$,
  deviceSetupPhase$,
  deviceSetupSurface$,
  type DeviceSetupSurface,
  openDeviceSetup$,
  selectSetupSystem$,
  setupSystem$,
  type SetupSystem,
  startDeviceInstall$,
} from "../../signals/device-setup.ts";
import {
  LinuxInstallCommand,
  LinuxInstallControl,
  MacInstallControl,
} from "./app-install-controls.tsx";
import { DevicePresence } from "./computer-identity.tsx";
import { deviceConnectedImg } from "./platform-assets.ts";

const SYSTEMS = ["mac", "linux"] as const satisfies readonly SetupSystem[];

function StepMark({ state }: { readonly state: "todo" | "busy" | "done" }) {
  return (
    <span className="flex size-5 shrink-0 items-center justify-center">
      {state === "busy" ? (
        <Loader2
          size={16}
          aria-hidden
          className="animate-spin text-muted-foreground motion-reduce:animate-none"
        />
      ) : state === "done" ? (
        <CircleCheck size={16} aria-hidden className="text-emerald-600" />
      ) : (
        <Circle size={16} aria-hidden className="text-muted-foreground/50" />
      )}
    </span>
  );
}

function SystemPicker() {
  const { t } = useTranslation();
  const system = useGet(setupSystem$);
  const select = useSet(selectSetupSystem$);
  return (
    <SegmentControl
      indicator
      size="sm"
      aria-label={t(($) => {
        return $.computers.setup.system;
      })}
      value={system}
      onValueChange={(next: SetupSystem) => {
        select(next);
      }}
    >
      {SYSTEMS.map((value) => {
        return (
          <SegmentControlItem key={value} value={value}>
            {t(($) => {
              return value === "mac"
                ? $.remoteDevices.mac
                : $.remoteDevices.linux;
            })}
          </SegmentControlItem>
        );
      })}
    </SegmentControl>
  );
}

function InstallStep() {
  const { t } = useTranslation();
  const mac = useGet(setupSystem$) === "mac";
  const pending = useGet(deviceSetupPhase$) === "install";
  const start = useSet(startDeviceInstall$);
  return (
    <ListRow
      below
      media={<StepMark state={pending ? "todo" : "done"} />}
      title={t(($) => {
        return $.computers.setup.install;
      })}
      description={t(($) => {
        return mac
          ? $.works.apps.mac.requirement
          : $.works.apps.linux.description;
      })}
      extra={
        mac ? undefined : (
          <div className="mt-3">
            <LinuxInstallCommand />
          </div>
        )
      }
    >
      {mac ? (
        <MacInstallControl primary={pending} onInstall={start} />
      ) : (
        <LinuxInstallControl primary={pending} onInstall={start} />
      )}
    </ListRow>
  );
}

function SignInStep() {
  const { t } = useTranslation();
  const mac = useGet(setupSystem$) === "mac";
  const connected = useGet(deviceSetupPhase$) === "connected";
  return (
    <ListRow
      media={<StepMark state={connected ? "done" : "todo"} />}
      title={t(($) => {
        return mac ? $.computers.setup.signIn : $.computers.setup.terminal;
      })}
      description={t(($) => {
        return mac
          ? $.computers.setup.signInHint
          : $.computers.setup.terminalHint;
      })}
    />
  );
}

function ConnectionStep() {
  const { t } = useTranslation();
  const phase = useGet(deviceSetupPhase$);
  const computer = useGet(connectedComputer$);
  const online = useLastResolved(connectedComputerOnline$) ?? null;
  return (
    <ListRow
      role="status"
      media={
        <StepMark
          state={computer ? "done" : phase === "waiting" ? "busy" : "todo"}
        />
      }
      title={
        computer ? (
          <span className="wrap-anywhere">{computer.displayName}</span>
        ) : (
          t(($) => {
            return phase === "waiting"
              ? $.computers.setup.waiting
              : $.computers.setup.online;
          })
        )
      }
      description={
        computer ? (
          <DevicePresence online={online} sharedWithMe={false} />
        ) : (
          t(($) => {
            return $.computers.setup.later;
          })
        )
      }
    >
      {/* The row keeps the picture's height, so the dialog does not jump. */}
      <span className="flex h-12 items-center">
        {computer && (
          <img
            src={deviceConnectedImg}
            alt=""
            width={72}
            height={48}
            className="h-12 w-18 object-contain"
          />
        )}
      </span>
    </ListRow>
  );
}

function DeviceSetupContent() {
  const { t } = useTranslation();
  const connected = useGet(deviceSetupPhase$) === "connected";
  return (
    <>
      <DialogHeader className="pr-8 text-left">
        <DialogTitle>
          {t(($) => {
            return window.okouDesktop
              ? $.computers.connectAnother
              : $.computers.connect;
          })}
        </DialogTitle>
        <DialogDescription className="text-pretty">
          {t(($) => {
            return $.computers.connectDescription;
          })}
        </DialogDescription>
      </DialogHeader>
      <DialogBody>
        <ListGroup
          title={t(($) => {
            return $.computers.setup.system;
          })}
          action={<SystemPicker />}
        >
          <InstallStep />
          <SignInStep />
          <ConnectionStep />
        </ListGroup>
      </DialogBody>
      <DialogFooter>
        <DialogClose
          render={<Button variant={connected ? "default" : "neutral"} />}
        >
          {t(($) => {
            return connected ? $.chat.sharing.done : $.actions.close;
          })}
        </DialogClose>
      </DialogFooter>
    </>
  );
}

export function DeviceSetupDialog({
  open,
  onOpenChange,
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      {/* The content reads the setup state, so it mounts with the open dialog. */}
      <DialogContent maxWidth={560}>
        <DeviceSetupContent />
      </DialogContent>
    </Dialog>
  );
}

/**
 * Connecting the first computer replaces the empty state that offered it. The
 * dialog therefore lives with the surface rather than with its button, and can
 * show that the computer connected.
 */
export function DeviceSetupMount({
  surface,
}: {
  readonly surface: DeviceSetupSurface;
}) {
  const open = useGet(deviceSetupSurface$) === surface;
  const close = useSet(closeDeviceSetup$);
  return <DeviceSetupDialog open={open} onOpenChange={close} />;
}

export function ConnectDeviceButton({
  surface = "page",
  onClick,
  ...props
}: Pick<ButtonProps, "id" | "className" | "variant" | "size" | "onClick"> & {
  readonly surface?: DeviceSetupSurface;
}) {
  const { t } = useTranslation();
  const open = useSet(openDeviceSetup$);
  return (
    <Button
      aria-haspopup="dialog"
      {...props}
      onClick={(event) => {
        onClick?.(event);
        open(surface);
      }}
    >
      <Plus aria-hidden />
      {t(($) => {
        return $.computers.connect;
      })}
    </Button>
  );
}
