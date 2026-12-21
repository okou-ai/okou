use super::super::super::*;
use super::super::support::{
    minimal_context, mock_run_config, push_job, shutdown, test_profiles, wait_discover_entered,
    wait_usage_flush_requested,
};

async fn install_usage_flush_child(
    config: &mut RunConfig,
    hold_flush_reply: bool,
) -> tokio::io::Lines<tokio::io::BufReader<tokio::process::ChildStdout>> {
    use std::os::unix::fs::PermissionsExt;
    use tokio::io::AsyncBufReadExt;

    let directory = config.paths.base_dir.join("addon-control");
    std::fs::create_dir_all(&directory).unwrap();
    std::fs::set_permissions(&directory, std::fs::Permissions::from_mode(0o700)).unwrap();
    config
        .proxy
        .mitm
        .set_control_directory_for_test(directory.clone());
    let mut child = tokio::process::Command::new("python3")
        .arg("-u").arg("-c").arg(r#"
import json, os, socket, struct, sys, threading, time
from pathlib import Path
root = Path(sys.argv[1])
hold = sys.argv[2] == 'true'
fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY)
listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
listener.bind(f'/proc/self/fd/{fd}/control.sock')
listener.listen(8)

def read_exact(conn, size):
    result = b''
    while len(result) < size:
        data = conn.recv(size - len(result))
        if not data:
            raise EOFError()
        result += data
    return result

def handle(conn):
    with conn:
        conn.settimeout(5)
        size, = struct.unpack('!I', read_exact(conn, 4))
        req = json.loads(read_exact(conn, size))
        assert req['generation'] == 'test-usage-state-id'
        method = req['method']
        if method == 'catalog.warm':
            data = {'state': 'unavailable', 'file': None, 'reason': 'cache_path_missing'}
        elif method == 'delivery.flush':
            assert req['params'] == {}
            print('flush-received', flush=True)
            until = time.monotonic() + 5
            while hold and not (root / 'release').exists():
                assert time.monotonic() < until
                time.sleep(0.01)
            data = {'state': 'admitted'}
        elif method == 'delivery.drain':
            data = {'state': 'quiescent', 'snapshot': {
                'flows': 0, 'buffered': 0, 'reports': 0,
                'workerActive': False, 'wakePending': False, 'closed': False,
                'drainActive': True, 'flushFailures': 0,
                'outcomes': {'success': 0, 'retryable_failure': 0, 'permanent_failure': 0}}}
        elif method == 'logs.flush':
            params = req['params']
            path = Path(params['path'])
            assert path.name == 'network-' + params['runId'] + '.jsonl'
            with path.open('a') as output:
                output.write(json.dumps({'timestamp':'2026-01-01T00:00:02Z', 'type':'dns', 'host':'addon.example', 'port':53}) + '\n')
            data = dict(params, boundary=1, pending=0, state='processed')
        else:
            raise AssertionError(method)
        payload = json.dumps({'requestId':req['requestId'], 'generation':req['generation'], 'type':'result', 'data':data}).encode()
        conn.sendall(struct.pack('!I', len(payload)) + payload)
print('ready', flush=True)
while True:
    conn, _ = listener.accept()
    threading.Thread(target=handle, args=(conn,), daemon=True).start()
"#)
        .arg(directory).arg(hold_flush_reply.to_string())
        .stdin(std::process::Stdio::null()).stdout(std::process::Stdio::piped())
        .kill_on_drop(true).spawn().unwrap();
    let mut lines = tokio::io::BufReader::new(child.stdout.take().unwrap()).lines();
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(2), lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .as_deref(),
        Some("ready")
    );
    config.proxy.mitm.set_child_for_test(child);
    lines
}

#[tokio::test]
async fn job_completion_requests_proxy_usage_flush_without_waiting() {
    let (mut config, env) = mock_run_config(test_profiles(), 8, 32768, 4);
    let mut child_lines = install_usage_flush_child(&mut config, true).await;
    let release = config.paths.base_dir.join("addon-control/release");
    let run_handle = tokio_util::task::AbortOnDropHandle::new(tokio::spawn(run(config)));
    wait_discover_entered(&env, Duration::from_secs(2)).await;
    let run_id = RunId::new_v4();
    push_job(&env, run_id, "vm0/default", Some(minimal_context(run_id)));
    assert!(
        env.handle
            .wait_completion(run_id, Duration::from_secs(5))
            .await
            .is_some(),
        "job completion must not wait for proxy delivery"
    );
    wait_usage_flush_requested(&env, Duration::from_secs(5)).await;
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(5), child_lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .as_deref(),
        Some("flush-received")
    );
    // The real control request reached the child, but its reply is still held.
    std::fs::write(release, b"release").unwrap();
    shutdown(&env, run_handle.detach()).await;
}
