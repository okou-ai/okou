use super::ActiveInputReaders;
use runner_types::ids::RunId;

#[tokio::test]
async fn retiring_a_reader_preserves_its_replacement() {
    let readers = ActiveInputReaders::default();
    let run = RunId::new_v4();
    let first = readers.register(run);
    let replacement = readers.register(run);
    readers.wake(&[run]);
    assert!(futures_util::poll!(Box::pin(first.wake.notified())).is_pending());
    assert!(futures_util::poll!(Box::pin(replacement.wake.notified())).is_ready());
    drop(first);
    readers.wake(&[run]);
    assert!(futures_util::poll!(Box::pin(replacement.wake.notified())).is_ready());
    drop(replacement);
    assert!(readers.by_run.lock().unwrap().is_empty());
}
