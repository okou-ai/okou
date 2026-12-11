//! Drop the Mach exception handler inherited from Okou Desktop.
//!
//! Okou Desktop launches `okou-gateway pipe-host` as a child process. The
//! Sentry crash reporter inside the app registers task-level Mach exception
//! ports, and those survive `fork`/`exec`, so the gateway and every command it
//! spawns would report `EXC_BAD_ACCESS` and similar faults to the app instead
//! of receiving `SIGSEGV`/`SIGBUS`. Sentry answers only the first two
//! exceptions in the app's lifetime and then stops listening, so every later
//! fault blocks the faulting thread forever. Runtimes that recover from those
//! signals (Go `recover`, the JVM) then hang.
//!
//! Resetting the masks Sentry registers to `MACH_PORT_NULL` matches a process
//! started by launchd: faults turn into BSD signals delivered to the faulting
//! process itself.

type KernReturn = libc::c_int;
type MachPort = libc::c_uint;

const KERN_SUCCESS: KernReturn = 0;
const MACH_PORT_NULL: MachPort = 0;
const EXCEPTION_DEFAULT: libc::c_int = 1;
#[cfg(target_arch = "aarch64")]
const THREAD_STATE_NONE: libc::c_int = 5;
#[cfg(target_arch = "x86_64")]
const THREAD_STATE_NONE: libc::c_int = 13;

/// EXC_MASK_BAD_ACCESS | EXC_MASK_BAD_INSTRUCTION | EXC_MASK_ARITHMETIC |
/// EXC_MASK_SOFTWARE | EXC_MASK_BREAKPOINT, the set SentryCrash registers.
const CRASH_REPORTER_MASK: libc::c_uint = (1 << 1) | (1 << 2) | (1 << 3) | (1 << 5) | (1 << 6);

unsafe extern "C" {
    static mach_task_self_: MachPort;
    fn task_set_exception_ports(
        task: MachPort,
        exception_mask: libc::c_uint,
        new_port: MachPort,
        behavior: libc::c_int,
        new_flavor: libc::c_int,
    ) -> KernReturn;
}

/// Must run before the gateway spawns any child process. Returns the Mach
/// error code on failure.
pub fn reset_inherited_exception_ports() -> Result<(), KernReturn> {
    // SAFETY: `mach_task_self_` is initialized by libSystem before `main`, and
    // the call only replaces this task's own exception port registrations.
    let kr = unsafe {
        task_set_exception_ports(
            mach_task_self_,
            CRASH_REPORTER_MASK,
            MACH_PORT_NULL,
            EXCEPTION_DEFAULT,
            THREAD_STATE_NONE,
        )
    };
    if kr == KERN_SUCCESS { Ok(()) } else { Err(kr) }
}
