use std::{env, io, path::Path};

use guest_contracts::agent_instructions::{
    CHECK_AFTER_RESTORE_IDENTITY_ENV, RestoredInstructionCheck, RestoredInstructionIdentity,
};
use guest_contracts::home_mount::HOME_DIR;
use guest_storage_apply::ApplyFailure;
use nix::unistd::{Gid, Uid, User, initgroups, setgid, setgroups, setuid};

pub(super) fn check(metadata: &[u8]) -> RestoredInstructionCheck {
    if let Err(error) = drop_to_sandbox_user() {
        eprintln!("guest-state-restore: failed to select sandbox user: {error}");
        return RestoredInstructionCheck::Failed;
    }
    match guest_storage_apply::check_agent_instructions(Path::new(HOME_DIR), metadata) {
        Ok(checked) if checked.memory_root_present => RestoredInstructionCheck::CurrentWithMemory,
        Ok(checked) if checked.instructions_current => RestoredInstructionCheck::Current,
        Ok(_) => RestoredInstructionCheck::Missing,
        Err(error) => {
            eprintln!("guest-state-restore: Instruction file check failed: {error}");
            match ApplyFailure::from_target_io(&error) {
                ApplyFailure::TargetUnavailable => RestoredInstructionCheck::TargetUnavailable,
                ApplyFailure::Failed | ApplyFailure::InlineArchiveStagingRequired => {
                    RestoredInstructionCheck::Failed
                }
            }
        }
    }
}

fn drop_to_sandbox_user() -> io::Result<()> {
    // The fixed helper has finished its privileged work. Change supplementary
    // groups and permanently drop the root identity before looking at Home.
    let (uid, gid) = match env::var(CHECK_AFTER_RESTORE_IDENTITY_ENV) {
        Ok(value) => {
            let identity: RestoredInstructionIdentity = serde_json::from_str(&value)?;
            let uid = Uid::from_raw(identity.uid);
            if uid.is_root() {
                return Err(io::Error::other("expected an unprivileged sandbox user"));
            }
            let groups: Vec<_> = identity.groups.into_iter().map(Gid::from_raw).collect();
            setgroups(&groups)?;
            (uid, Gid::from_raw(identity.gid))
        }
        Err(env::VarError::NotPresent) => {
            let user = User::from_name("user")?
                .filter(|user| !user.uid.is_root())
                .ok_or_else(|| io::Error::other("missing unprivileged sandbox user"))?;
            initgroups(c"user", user.gid)?;
            (user.uid, user.gid)
        }
        Err(error) => return Err(io::Error::other(error)),
    };
    setgid(gid)?;
    setuid(uid)?;
    Ok(())
}
