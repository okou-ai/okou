#!/usr/bin/env python3
"""Exercise the cleanup CLI with real files/flocks and external command fixtures."""

import contextlib
import fcntl
import fnmatch
import hashlib
import io
import json
import multiprocessing
import os
import re
import runpy
import select
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import unittest
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor, as_completed
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
TOOLS = ROOT / ".github/scripts/runner"
PYTHON_SHEBANG = (
    f"#!{sys.executable} -ISB\n"
    if " " not in sys.executable
    else "#!/usr/bin/env python3\n"
)
REAL_SLEEP = shlex.quote(shutil.which("sleep") or "sleep")
REAL_FLOCK = shlex.quote(shutil.which("flock") or "flock")
SYSTEMCTL_ENV_VARS = (
    "FIXTURE_HOST",
    "MUTATION_ERROR",
    "RELOAD_ERROR",
    "STALE_STRIPE_UNIT",
    "STAGING_STATE_ERROR",
    "STATE_ERROR",
    "DRAIN_FILES",
)


def _rpc_stub(tool, *, env_vars=(), pre_hook="", post_hook=""):
    # Forward CLI invocations to the per-test in-process dispatcher using pure
    # POSIX /bin/sh + NUL-delimited args and an fd-9 reply FIFO (avoiding low
    # inherited pass_fds lock descriptors and per-call Python startup cost).
    env_args = "".join(f' "${{{name}:-}}"' for name in env_vars)
    lines = ["#!/bin/sh", "set -eu"]
    if pre_hook:
        lines.append(pre_hook)
    lines.extend(
        [
            'id="$$"',
            'rpc="$FIXTURE/rpc"',
            'r="$rpc/r.$id"',
            'o="$rpc/o.$id"',
            'e="$rpc/e.$id"',
            '[ ! -e "$r" ] || rm -f "$r"',
            'mkfifo "$r"',
            'exec 9<>"$r"',
            f'printf \'%s\\0\' {shlex.quote(tool)}{env_args} "$@" > "$rpc/a.$id"',
            'printf \'%s\\n\' "$id" > "$rpc/req.fifo"',
            "IFS= read -r rc <&9",
            "exec 9>&-",
            '[ ! -s "$o" ] || cat "$o"',
            '[ ! -s "$e" ] || cat "$e" >&2',
        ]
    )
    if post_hook:
        lines.append(post_hook)
    lines.append('exit "$rc"')
    return "\n".join(lines) + "\n"


GH_STUB = _rpc_stub("gh")
NEON_STUB = _rpc_stub("neonctl")
SYSTEMCTL_STUB = _rpc_stub(
    "systemctl",
    env_vars=SYSTEMCTL_ENV_VARS,
    pre_hook=(
        'if [ "${1:-}" = stop ] && [ -n "${BLOCK_STOP:-}" ]; then\n'
        '  printf \'%s\\n\' "$$" > "$FIXTURE/ready"\n'
        f"  exec {REAL_SLEEP} 300\n"
        "fi"
    ),
    post_hook=(
        'if [ "$rc" -eq 0 ] && [ "${1:-}" = reset-failed ] && [ -n "${CLEANUP_RELOAD_GATE:-}" ]; then\n'
        '  : >> "$FIXTURE_HOST/cleanup-wrote-unit-files"\n'
        f'  {REAL_FLOCK} "$CLEANUP_RELOAD_GATE" true\n'
        "fi"
    ),
)

SSH = r"""import os,sys
root = os.environ['FIXTURE']
if sys.argv[1:4] == ['-v', '-n', '-T'] and sys.argv[-1] == 'true':
 print(f"debug1: fixture probe for {sys.argv[-2]}", file=sys.stderr)
 sys.exit(0)
host = sys.argv[1].split('@')[1].removesuffix('.vm3.ai')
args = sys.argv[2:]
hostdir = os.path.join(root, host)

def rtext(p):
 with open(p) as f:return f.read()
def wtext(p,s):
 with open(p,'w') as f:f.write(s)
def touch(p):
 open(p,'a').close()
def await_event(name):
 import select
 with open(os.path.join(root, name)) as event:
  assert select.select([event], [], [], 10)[0], name
  assert event.readline() == 'ready\n'

history=os.path.join(hostdir,'ssh.log')
if args[:4]==['sudo','python3','-','inventory']:
 with open(history,'a') as log:log.write('inventory\n')
 if host=='metal-b':
  failure=os.environ.get('INVENTORY_FAILURE')
  if failure=='reset-once' and rtext(history)=='inventory\n':
   print('{"9999":',flush=True);sys.exit(255)
  if failure=='command':sys.exit(7)
  if failure=='malformed':print('{"9999":');sys.exit(0)
elif args[:3]==['sudo','python3','-c'] and args[4:5]==['session']:
 with open(history,'a') as log:log.write('session\n')
elif args==['sudo','python3','-','maintain-host']:
 with open(history,'a') as log:log.write('maintain-host\n')
if os.environ.get('OFFLINE')==host:sys.exit(255)
if len(args)==1 and args[0].startswith('sudo bash -c '):
 import subprocess
 namespace=os.environ['JOB_REF'];lockdir=os.path.join(hostdir,'var/lock');os.makedirs(lockdir,exist_ok=True)
 lock=os.path.join(lockdir,f'vm0-runner-lifecycle-{namespace}.lock')
 command=args[0].removeprefix('sudo ').replace(f'/var/lock/vm0-runner-lifecycle-{namespace}.lock',lock)
 command=command.replace('/run/vm0-runner-lifecycle-receipts',os.path.join(hostdir,'receipts'))
 status=subprocess.call(['bash','-c',command])
 sys.exit(255 if os.environ.get('RELEASE_ERROR') else status)
os.environ['FIXTURE_HOST']=hostdir
if args[2]=='-c':
 import shlex
 source=shlex.split(args[3])[0]
 if os.environ.get('CUTOFF_ENOSPC') == host:
  source=("import errno, os\n"
          "def no_space(*args): raise OSError(errno.ENOSPC, os.strerror(errno.ENOSPC))\n"
          "os.pwrite = no_space\n"+source)
 if os.environ.get('STOP_CLOCK_STEP'):
  source='import runpy;runpy.run_path('+repr(os.path.join(root,'clock.py'))+');'+source
 command=[sys.executable,'-SB','-c',source,*args[4:],'--root',hostdir]
 failure = os.environ.get('READY_FAILURE')
 prior_lost = failure in ('prior-lost', 'prior-lost-command', 'prior-lost-repeat')
 if prior_lost or failure or os.environ.get('PARTIAL_RELEASE') or os.environ.get('RELEASE_ERROR'):
  import fcntl,json,signal,subprocess
  session_count = rtext(history).count('session\n')
  if prior_lost and host == 'metal-a' and session_count == 1:
   with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as worker:
    print(worker.stdout.readline(), end='', flush=True)
    await_event('disconnect-a')
    worker.stdin.close()
    worker.wait(timeout=5)
   sys.exit(7 if failure == 'prior-lost-command' else 255)
  if prior_lost and host == 'metal-a':
   # Reacquiring the first host while retaining B would invert lock order.
   for number in args[5:]:
    path = os.path.join(root, 'metal-b/var/lock', f'vm0-runner-lifecycle-pr-{number}.lock')
    with open(path) as lock:
     fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
   if failure == 'prior-lost-repeat':
    sys.exit(255)
  failure = failure if host == 'metal-b' else None
  if failure == 'invalid':
   print('{"ready":[]}')
   sys.exit(255)
  if failure == 'command':
   sys.exit(7)
  if failure == 'reset-always' or (
   (failure == 'reset-once' or (prior_lost and host == 'metal-b')) and session_count == 1
  ):
   if failure == 'reset-always' and session_count == 1:
    # Model SIGTERM missing the idle wait. EOF must still free the lock for the retry.
    command = ['env', '--block-signal=TERM', *command]
   with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as worker:
    def readiness_timeout(_signum, _frame):
     touch(os.path.join(root, 'worker-ready-timeout'))
     sys.exit('worker readiness timed out')

    try:
     # Bound the whole line, even if the worker writes only a prefix.
     signal.signal(signal.SIGALRM, readiness_timeout)
     signal.alarm(10)
     ready = worker.stdout.readline()
     signal.alarm(0)
     if not ready.endswith(b'\n') or json.loads(ready) != {'ready': [int(n) for n in args[5:]]}:
      raise ValueError('invalid worker readiness')
     sys.stdout.write('{"ready":')
     sys.stdout.flush()
     touch(os.path.join(root, 'partial-ready'))
     worker.stdin.close()
     # Only simulate SSH exit 255 after the worker handled stdin EOF.
     if worker.wait(timeout=5) != 128 + signal.SIGTERM:
      touch(os.path.join(root, 'unexpected-worker-exit'))
      sys.exit('unexpected worker exit after partial readiness')
    except ValueError:
     touch(os.path.join(root, 'invalid-worker-ready'))
     sys.exit('invalid worker readiness')
    except subprocess.TimeoutExpired:
     touch(os.path.join(root, 'worker-exit-timeout'))
     sys.exit('worker exit timed out after partial readiness')
    finally:
     signal.alarm(0)
     # Popen.__exit__ would otherwise wait indefinitely after a timeout.
     if worker.poll() is None:
      worker.kill()
      worker.wait(timeout=5)
   # A session start alone does not prove we delivered the partial reply.
   with open(os.path.join(root, 'resets.log'), 'a') as log:
    log.write('reset\n')
   sys.exit(255)
  retiring_b = prior_lost and host == 'metal-b' and session_count == 2
  if retiring_b:
   wtext(os.path.join(root, 'disconnect-a'), 'ready\n')
   await_event('diagnosing-a')
  if retiring_b or os.environ.get('PARTIAL_RELEASE'):
   with subprocess.Popen(command,stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,bufsize=1) as worker:
    print(worker.stdout.readline(),end='',flush=True)
    for line in sys.stdin:
     worker.stdin.write(line);worker.stdin.flush()
     if json.loads(line)['operation']=='heartbeat':continue
     reply=worker.stdout.readline()
     if json.loads(reply).get('released'):
      if retiring_b:
       touch(os.path.join(root, 'released-b'))
       drop_receipt = os.environ.get('DROP_RESTART_RELEASE')
       if not drop_receipt:
        print(reply, end='', flush=True)
       worker.stdin.close()
       status = worker.wait(timeout=5)
       sys.exit(255 if drop_receipt else status)
      worker.stdin.close();worker.wait(timeout=5)
      sys.stdout.write('{"released":');sys.stdout.flush()
      with open(os.path.join(root,'reply-ready'),'w') as ready:ready.write(str(os.getpid())+'\n')
      signal.pause()
     print(reply,end='',flush=True)
    worker.stdin.close();sys.exit(worker.wait())
  if os.environ.get('RELEASE_ERROR'):
   subprocess.call(command);sys.exit(255)
 os.execv(sys.executable,command)
os.execv(sys.executable,[sys.executable,'-SB',*args[2:],'--root',hostdir])
"""

BLOCKED_DIAGNOSTICS = r"""
import os
import sys
import time
from pathlib import Path

args = sys.argv[1:]
if len(args) == 2 and args[0] == "master":
    probe = Path(args[1]).read_text()
    failure = os.environ.get("READY_FAILURE")
    root = Path(os.environ["FIXTURE"])
    if failure in ("prior-lost", "prior-lost-command", "prior-lost-repeat") and "metal-a.vm3.ai" in probe:
        (root / "diagnosing-a").write_text("ready\n")
        # Keep the wrapper alive briefly after the native command closes.
        time.sleep(1.5)
    elif failure == "reset-once" and "metal-b.vm3.ai" in probe:
        # Reproduce diagnostics finishing after the former five-second exit wait.
        (root / "diagnosing-b").touch()
        time.sleep(6)
        (root / "delay-complete").touch()
os.execv(sys.executable, [sys.executable, os.environ["FIXTURE_RENDERER"], *args])
"""

CLOCK = r"""import os,sys,threading,time
clock=os.path.join(os.environ['FIXTURE_HOST'],'clock')
with open(clock,'w') as f:f.write('0')
real_monotonic=time.monotonic;real_sleep=time.sleep;owner=threading.current_thread()
def controlled():
 # Keep subprocess transport and heartbeat clocks real while advancing the CLI.
 return threading.current_thread() is owner and sys._getframe(2).f_globals.get('__name__')=='__main__'
def monotonic():
 if controlled():
  with open(clock) as f:return real_monotonic()+float(f.read())
 return real_monotonic()
def sleep(seconds):
 if controlled():
  with open(clock) as f:current=float(f.read())
  with open(clock,'w') as f:f.write(str(current+max(seconds,float(os.environ['STOP_CLOCK_STEP']))))
 else:real_sleep(seconds)
time.monotonic=monotonic;time.sleep=sleep
"""

STRIPE_SSH = r"""import io,json,os,shlex,sys
fixture=os.environ['FIXTURE']
assert sys.argv[1:3]==['-T','ubuntu@metal-b']
args=shlex.split(sys.argv[3])
assert args[:5]==['sudo','-n','/usr/bin/python3','-I','-c']
root=os.path.join(fixture,'metal-b')
submit=len(args)==7
with open(os.path.join(root,'stripe-ssh.log'),'a') as log:
 log.write(('submit' if submit else 'observe')+'\n')
os.environ['FIXTURE_HOST']=root
os.environ['PATH']=os.path.join(fixture,'stripe-bin')+':'+os.environ['PATH']
sys.argv=['-c',root,*args[7:]]
buf=io.StringIO()
old_stdout=sys.stdout
sys.stdout=buf
try:
 exec(compile(args[5],'<stripe-ssh>','exec'),{'__name__':'__main__'})
 returncode=0
except SystemExit as exc:
 if exc.code is None:returncode=0
 elif isinstance(exc.code,int):returncode=exc.code
 else:
  print(exc.code,file=sys.stderr)
  returncode=1
except Exception:
 import traceback
 traceback.print_exc()
 returncode=1
finally:
 sys.stdout=old_stdout
output=buf.getvalue()
if not returncode:
 if submit and os.environ.get('DROP_STRIPE_REPLIES'):
  print('{"operation":',end='')
  sys.exit(255)
 if not submit and os.environ.get('DROP_STRIPE_REPLIES'):
  record=json.loads(output)['record']
  lost=os.path.join(root,'ready-reply-lost')
  if record and record['status']=='ready' and not os.path.exists(lost):
   open(lost,'a').close()
   sys.exit(255)
print(output,end='')
sys.exit(returncode)
"""

STRIPE_SYSTEMD_RUN = """#!/bin/sh
set -eu
while [ "$#" -gt 0 ] && [ "$1" != "/usr/bin/python3" ]; do
    shift
done
[ "$#" -gt 0 ] || exit 1
shift
setsid "$FIXTURE_PYTHON" -SB "$@" </dev/null >>"$FIXTURE_HOST/stripe-worker.log" 2>&1 &
printf '%s\\n' "$!" >>"$FIXTURE_HOST/stripe-worker.pids"
"""

STRIPE_INSTALL = """#!/bin/sh
set -eu
[ "$#" -eq 1 ] || exit 1
[ "${1##*/}" = "ensure-stripe-cli.sh" ] || exit 1
mkdir "$STRIPE_CLI_INSTALL_DIR"
: >"$STRIPE_CLI_INSTALL_DIR/stripe"
"""


class CleanupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.rpc_dir = self.root / "rpc"
        self.rpc_dir.mkdir()
        self.req_fifo = self.rpc_dir / "req.fifo"
        os.mkfifo(self.req_fifo)
        self._req_fifo_fd = os.open(self.req_fifo, os.O_RDWR)
        self._fixture_thread = threading.Thread(
            target=self._serve_fixture_rpc, daemon=True
        )
        self._fixture_thread.start()
        self.addCleanup(self._stop_fixture_server)
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        for name, script in (
            ("gh", GH_STUB),
            ("neonctl", NEON_STUB),
            ("ssh", PYTHON_SHEBANG + SSH),
            ("systemctl", SYSTEMCTL_STUB),
        ):
            path = bin_dir / name
            path.write_text(script)
            path.chmod(0o755)
        for host in ("metal-a", "metal-b"):
            (self.root / host).mkdir()
        (self.root / "clock.py").write_text(CLOCK)
        self.github()
        self.env = {
            **os.environ,
            "PATH": f"{bin_dir}:{os.environ['PATH']}",
            "FIXTURE": str(self.root),
            "GH_TOKEN": "fixture",
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_RUN_ID": "123",
            "METAL_HOSTS": "metal-a,metal-b",
            "METAL_USER": "ubuntu",
        }

    def _stop_fixture_server(self):
        try:
            with contextlib.suppress(OSError):
                os.write(self._req_fifo_fd, b"STOP\n")
            self._fixture_thread.join(timeout=5)
        finally:
            with contextlib.suppress(OSError):
                os.close(self._req_fifo_fd)

    def _serve_fixture_rpc(self):
        fd = self._req_fifo_fd
        buf = b""
        while True:
            try:
                chunk = os.read(fd, 4096)
            except OSError:
                return
            if not chunk:
                return
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                if line == b"STOP":
                    return
                if not line:
                    continue
                req_id = line.decode()
                self._process_rpc_request(req_id)

    def _process_rpc_request(self, req_id):
        req_file = self.rpc_dir / f"a.{req_id}"
        out_file = self.rpc_dir / f"o.{req_id}"
        err_file = self.rpc_dir / f"e.{req_id}"
        reply_fifo = self.rpc_dir / f"r.{req_id}"
        rc, stdout, stderr = 1, "", ""
        try:
            raw = req_file.read_bytes()
            req_file.unlink(missing_ok=True)
            fields = [
                part.decode("utf-8", "surrogateescape")
                for part in raw.removesuffix(b"\0").split(b"\0")
            ]
            rc, stdout, stderr = self._dispatch_fixture_rpc(fields)
        except SystemExit as exc:
            if exc.code is None:
                rc = 0
            elif isinstance(exc.code, int):
                rc = exc.code
            else:
                stderr = f"{exc.code}\n"
        except (
            AssertionError,
            LookupError,
            OSError,
            RuntimeError,
            StopIteration,
            TypeError,
            ValueError,
        ):
            stderr = traceback.format_exc()
        finally:
            if stdout:
                out_file.write_bytes(stdout.encode("utf-8", "surrogateescape"))
            else:
                out_file.unlink(missing_ok=True)
            if stderr:
                err_file.write_bytes(stderr.encode("utf-8", "surrogateescape"))
            else:
                err_file.unlink(missing_ok=True)
            # Timed-out or killed clients may have already closed/removed reply_fifo.
            with contextlib.suppress(OSError):
                rfd = os.open(reply_fifo, os.O_WRONLY | os.O_NONBLOCK)
                try:
                    os.write(rfd, f"{rc}\n".encode("ascii"))
                finally:
                    os.close(rfd)
            reply_fifo.unlink(missing_ok=True)

    def _dispatch_fixture_rpc(self, fields):
        tool = fields[0]
        if tool == "gh":
            return self._handle_gh(fields[1:])
        if tool == "neonctl":
            return self._handle_neon(fields[1:])
        if tool == "systemctl":
            env_count = len(SYSTEMCTL_ENV_VARS)
            env = dict(zip(SYSTEMCTL_ENV_VARS, fields[1 : 1 + env_count], strict=True))
            return self._handle_systemctl(env, fields[1 + env_count :])
        return 1, "", f"unexpected rpc tool: {tool}\n"

    def _handle_gh(self, args):
        root = self.root
        github_path = root / "github.json"
        data = json.loads(github_path.read_text())
        with (root / "github.log").open("a") as log:
            log.write(json.dumps(args) + "\n")
        if "graphql" in args:
            query = next(a[6:] for a in args if a.startswith("query="))
            numbers = [
                int(n) for n in re.findall(r"pullRequest\(number:(\d+)\)", query)
            ]
            pulls = {}
            for n in numbers:
                locked = True
                for host in ("metal-a", "metal-b"):
                    lockdir = root / host / "var/lock"
                    lockdir.mkdir(parents=True, exist_ok=True)
                    # BlockingIOError means another process holds the lifecycle lock.
                    with (
                        (lockdir / f"vm0-runner-lifecycle-pr-{n}.lock").open(
                            "a"
                        ) as lock,
                        contextlib.suppress(BlockingIOError),
                    ):
                        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        locked = False
                reopened = data.get("reopen") == n
                if locked and data.get("reopen_after_recovery") == n:
                    reopened = (root / "metal-a/ssh.log").read_text().count(
                        "session\n"
                    ) == 2
                state = (
                    "OPEN" if (locked or data.get("preview")) and reopened else "CLOSED"
                )
                pulls[f"p{n}"] = {
                    "number": n,
                    "state": state,
                    "createdAt": "2026-10-01T00:00:00Z",
                    "closedAt": "2026-10-02T00:00:00Z",
                    "headRefName": "reused",
                    "headRepository": {"nameWithOwner": "okou-ai/okou"},
                }
                if "headRefOid" in query:
                    pulls[f"p{n}"]["headRefOid"] = "b" * 40
                pulls[f"p{n}"].update(
                    {
                        k: v
                        for k, v in data.get("pulls", {}).get(str(n), {}).items()
                        if k in query
                    }
                )
            return 0, json.dumps({"data": {"repository": pulls}}) + "\n", ""
        if any(a.endswith("/actions/runs") for a in args):
            if data.get("api_error"):
                return 1, "", ""
            if data.get("reopen_during_owners"):
                data["reopen"] = data["reopen_during_owners"]
                github_path.write_text(json.dumps(data))
            status = next(a.split("=", 1)[1] for a in args if a.startswith("status="))
            if status in data.get("run_pages", {}):
                scans = data["run_pages"][status]
                pages = scans[0]
                if len(scans) > 1:
                    scans.pop(0)
                    github_path.write_text(json.dumps(data))
                return 0, json.dumps(pages) + "\n", ""
            runs = [dict(r) for r in data.get("runs", []) if r["status"] == status]
            if (
                data.get("hide_owners_after_recovery")
                and (root / "metal-a/ssh.log").read_text().count("session\n") == 2
            ):
                runs = []
            if data.get("churn"):
                call_count = len((root / "github.log").read_text().splitlines())
                for run in runs:
                    run["id"] += call_count
            pages = [
                {"total_count": len(runs), "workflow_runs": runs[offset : offset + 100]}
                for offset in range(0, min(len(runs), 1000), 100)
            ]
            return (
                0,
                json.dumps(pages or [{"total_count": 0, "workflow_runs": []}]) + "\n",
                "",
            )
        if any(a.endswith("/cancel") for a in args):
            assert args[args.index("--method") + 1] == "POST"
            code = data.get("cancel_status", 202)
            return (0 if code == 202 else 1), f"HTTP/2.0 {code}\n", ""
        if any("/actions/runs/" in a for a in args):
            run_id = next(a.rsplit("/", 1)[1] for a in args if "/actions/runs/" in a)
            if data.get("preview") and run_id not in data.get("run_details", {}):
                record = next(r for r in data["runs"] if str(r["id"]) == run_id)
                if record.pop("finish_on_next_read", False):
                    if data.get("fail_completion_read"):
                        return 1, "", ""
                    data["runs"].remove(record)
                    record["status"] = "completed"
                    data.setdefault("run_details", {})[run_id] = record
                    data["runs"].extend(data.pop("late_runs", []))
                else:
                    record["finish_on_next_read"] = True
                github_path.write_text(json.dumps(data))
                return 0, json.dumps(record) + "\n", ""
            record = data.get("run_details", {}).get(run_id)
            if record is None:
                return 1, "", ""
            text = record["created_at"] if "--jq" in args else json.dumps(record)
            return 0, text + "\n", ""
        if any("/commits/" in a for a in args):
            return (
                0,
                json.dumps([[{"number": n} for n in data.get("associated", [])]])
                + "\n",
                "",
            )
        if "repos/okou-ai/okou/pulls" in args:
            if data.get("head_error"):
                return 1, "", ""
            pages = (
                data.get("head_pages", [[]])
                if "state=all" in args and "head=okou-ai:reused" in args
                else [[]]
            )
            return (
                0,
                json.dumps(pages if "--paginate" in args else pages[:1]) + "\n",
                "",
            )
        return 1, "", "unexpected gh call\n"

    def _handle_neon(self, args):
        assert args[0] == "branches" and args[args.index("--project-id") + 1] == "test"
        if args[1] == "list":
            return 0, (self.root / "branches.json").read_text() + "\n", ""
        if args[1] == "delete":
            with (self.root / "deleted").open("a") as deleted:
                deleted.write(args[2] + "\n")
            path = self.root / "github.json"
            state = json.loads(path.read_text())
            if "late_runs" in state:
                state.setdefault("runs", []).extend(state.pop("late_runs"))
                path.write_text(json.dumps(state))
            return 0, "", ""
        return 1, "", "unexpected neonctl call\n"

    def _handle_systemctl(self, env, args):
        host_root = Path(env["FIXTURE_HOST"])
        op = args[0]
        with (host_root / "systemctl.log").open("a") as log:
            log.write(json.dumps(args, separators=(",", ":")) + "\n")
        if env.get("MUTATION_ERROR") and op in ("stop", "disable", "reset-failed"):
            return 1, "", f"manager rejected {op}\n"
        if op == "daemon-reload":
            if env.get("RELOAD_ERROR"):
                return 1, "", "manager rejected daemon-reload\n"
            return 0, "", ""
        roots = ("etc/systemd/system", "run/systemd/system", "run/systemd/transient")
        names = [a for a in args[1:] if a.endswith(".service")]
        if op == "disable":
            for rel in roots:
                full = host_root / rel
                if full.is_dir():
                    for entry in full.iterdir():
                        if entry.name.endswith(".wants") and entry.is_dir():
                            for name in names:
                                (entry / name).unlink(missing_ok=True)
            return 0, "", ""
        files = {}
        for rel in roots:
            full = host_root / rel
            if full.is_dir():
                for entry in full.iterdir():
                    if entry.name.endswith(".service"):
                        files[entry.name] = f"/{rel}/{entry.name}"
        if (
            op == "show"
            and "--property=LoadState,FragmentPath,NeedDaemonReload" in args
        ):
            (name,) = names
            out = (
                "LoadState=loaded\n"
                f"FragmentPath={host_root / files[name].lstrip('/')}\n"
                f"NeedDaemonReload={'yes' if env.get('STALE_STRIPE_UNIT') else 'no'}\n"
            )
            return 0, out, ""
        statefile = host_root / "states.json"
        states = json.loads(statefile.read_text()) if statefile.exists() else {}
        jobsfile = host_root / "stop-jobs.json"
        jobs = json.loads(jobsfile.read_text()) if jobsfile.exists() else {}
        if op == "list-units":
            patterns = [a for a in args[1:] if not a.startswith("-")]
            if (
                env.get("STAGING_STATE_ERROR") == host_root.name
                and "vm0-runner-staging*.service" in patterns
            ):
                return 1, "", ""
            lines = [
                f"{name} loaded inactive dead Fixture\n"
                for name in sorted(states)
                if any(fnmatch.fnmatch(name, p) for p in patterns)
            ]
            return 0, "".join(lines), ""
        if op == "show":
            stopped = (host_root / "stopped").exists()
            if env.get("STATE_ERROR") and stopped:
                return 1, "", ""
            if env.get("DRAIN_FILES") and stopped:
                events = (
                    host_root
                    / "sys/fs/cgroup/system.slice/fixture.service/cgroup.events"
                )
                files_to_watch = json.loads(env["DRAIN_FILES"])
                if (
                    os.path.basename(files_to_watch["unit"]) in names
                    and "populated 1" in events.read_text()
                ):
                    observations = host_root / "drain.log"
                    second = observations.exists()
                    present = {
                        key: os.path.exists(path)
                        for key, path in files_to_watch.items()
                    }
                    with observations.open("a") as log:
                        log.write(json.dumps(present) + "\n")
                    if second:
                        events.write_text("populated 0\nfrozen 0\n")
            for name in names:
                if (
                    name in jobs
                    and jobs[name] is not None
                    and float((host_root / "clock").read_text()) >= jobs[name]
                ):
                    states[name].update(ActiveState="inactive", MainPID="0", Job="")
                    (host_root / "run/systemd/transient" / name).unlink(missing_ok=True)
                    del jobs[name]
            statefile.write_text(json.dumps(states))
            jobsfile.write_text(json.dumps(jobs))
            include_exec_start = any(
                a.startswith("--property=") and "ExecStart" in a for a in args
            )
            missing = False
            chunks = []
            for name in names:
                state = {
                    "Id": name,
                    "LoadState": "loaded" if name in files else "not-found",
                    "ActiveState": "inactive",
                    "MainPID": "0",
                    "ControlGroup": "",
                    "FragmentPath": files.get(name, ""),
                    "Job": "",
                }
                state.update(states.get(name, {}))
                missing = missing or (
                    not include_exec_start and state["LoadState"] == "not-found"
                )
                chunks.append("\n".join(f"{k}={v}" for k, v in state.items()) + "\n\n")
            return (4 if missing else 0), "".join(chunks), ""
        if op in ("stop", "reset-failed"):
            (host_root / "stopped").touch()
            delaysfile = host_root / "stop-delays.json"
            delays = json.loads(delaysfile.read_text()) if delaysfile.exists() else {}
            for name in names:
                if op == "stop" and name in delays:
                    states.setdefault(name, {}).update(
                        ActiveState="deactivating", Job="91"
                    )
                    jobs[name] = (
                        None
                        if delays[name] is None
                        else float((host_root / "clock").read_text()) + delays[name]
                    )
                else:
                    states.setdefault(name, {}).update(
                        ActiveState="inactive", MainPID="0", Job=""
                    )
            if op == "stop":
                for name in names:
                    if name not in jobs:
                        (host_root / "run/systemd/transient" / name).unlink(
                            missing_ok=True
                        )
            statefile.write_text(json.dumps(states))
            jobsfile.write_text(json.dumps(jobs))
            return 0, "", ""
        if op == "start":
            (name,) = names
            ref = name.removeprefix("vm0-stripe-listener-").removesuffix(".service")
            directory = host_root / "var/lib/vm0-runner/stripe" / ref
            with (
                host_root / "var/lock" / f"vm0-runner-lifecycle-{ref}.lock"
            ).open() as lock:
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    # Expected: caller holds the lifecycle lock across systemctl start.
                    pass
                else:
                    return 1, "", "Stripe listener started outside the lifecycle lock\n"
            assert (directory / "bin/stripe").is_file()
            assert not states.get(name, {}).get("Job")
            states[name] = {"ActiveState": "active", "MainPID": "123"}
            statefile.write_text(json.dumps(states))
            (directory / "stripe-listen.log").write_text(
                "Ready! Your webhook signing secret is fixture\n"
            )
            return 0, "", ""
        if op == "is-active":
            active = all(states[name]["ActiveState"] == "active" for name in names)
            return (0 if active else 3), "", ""
        return 1, "", "unexpected systemctl call\n"

    def github(self, **data):
        (self.root / "github.json").write_text(json.dumps(data))

    def resource(self, path, host="metal-a", contents="fixture"):
        file = self.root / host / path.lstrip("/")
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(contents)
        return file

    def state(self, name, host="metal-a", **fields):
        file = self.root / host / "states.json"
        states = json.loads(file.read_text()) if file.exists() else {}
        states[name] = fields
        file.write_text(json.dumps(states))

    def cleanup_progress(self, host):
        # Report only fixture counts and allowlisted operation names, never arguments.
        log = host / "systemctl.log"
        if not log.exists():
            return "systemctl=0, last_command=none"
        lines = log.read_text().splitlines()
        operations = (
            "list-units",
            "show",
            "stop",
            "disable",
            "reset-failed",
            "daemon-reload",
            "start",
            "is-active",
        )
        last = "none"
        for line in reversed(lines):
            op = json.loads(line)[0]
            if op in operations:
                last = op
                break
        return f"systemctl={len(lines)}, last_command={last}"

    def worker(self, operation, *numbers, host="metal-a", reply_timeout=15, **env):
        if operation == "cleanup":
            args = [
                sys.executable,
                "-SB",
                str(TOOLS / "cleanup-metal-resources.py"),
                "session",
                *map(str, numbers),
                "--root",
                str(self.root / host),
            ]
            with subprocess.Popen(
                args,
                env={**self.env, "FIXTURE_HOST": str(self.root / host), **env},
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as process:

                def read_reply(phase):
                    self.assertTrue(
                        select.select([process.stdout], [], [], reply_timeout)[0],
                        f"cleanup timed out waiting for {phase}: "
                        f"{self.cleanup_progress(self.root / host)}",
                    )
                    line = process.stdout.readline()
                    if not line:
                        _, errors = process.communicate(timeout=5)
                        self.fail(
                            f"cleanup exited with {process.returncode} before {phase}: {errors}"
                        )
                    return json.loads(line)

                try:
                    self.assertEqual(read_reply("ready"), {"ready": sorted(numbers)})
                    process.stdin.write(
                        json.dumps(
                            {
                                "operation": "cleanup",
                                "closedAt": dict.fromkeys(
                                    numbers, "2026-10-02T00:00:00Z"
                                ),
                            }
                        )
                        + "\n"
                    )
                    process.stdin.flush()
                    result = read_reply("results")["results"]
                    process.stdin.write(json.dumps({"operation": "release"}) + "\n")
                    process.stdin.flush()
                    self.assertEqual(read_reply("release"), {"released": True})
                    process.stdin.close()
                    status = process.wait(timeout=15)
                    return subprocess.CompletedProcess(
                        args, status, json.dumps(result), process.stderr.read()
                    ), result
                finally:
                    if process.poll() is None:
                        process.kill()
                        process.wait(timeout=5)
        result = subprocess.run(
            [
                sys.executable,
                "-SB",
                str(TOOLS / "cleanup-metal-resources.py"),
                operation,
                *map(str, numbers),
                "--root",
                str(self.root / host),
            ],
            env={**self.env, "FIXTURE_HOST": str(self.root / host), **env},
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        return result, json.loads(result.stdout) if result.returncode == 0 else None

    def controller_progress(self):
        # Only report fixture counts and milestones, never arguments or raw logs.
        def calls(name):
            path = self.root / name
            return path.read_bytes().count(b"\n") if path.exists() else 0

        milestones = [
            name
            for name in ("partial-ready", "diagnosing-b", "delay-complete")
            if (self.root / name).exists()
        ]
        return (
            f"ssh(a,b)=({calls('metal-a/ssh.log')},{calls('metal-b/ssh.log')}), "
            f"milestones={milestones}, "
            f"github={calls('github.log')}, "
            f"systemctl(a,b)=({calls('metal-a/systemctl.log')},{calls('metal-b/systemctl.log')}), "
            f"drain_observations={calls('metal-a/drain.log')}"
        )

    def controller(self, *args, **env):
        with subprocess.Popen(
            [sys.executable, "-SB", str(TOOLS / "cleanup-metal-runners.py"), *args],
            env={**self.env, **env},
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ) as process:
            try:
                output, errors = process.communicate(timeout=30)
            except subprocess.TimeoutExpired:
                raise self.failureException(
                    f"cleanup controller timed out: {self.controller_progress()}"
                ) from None
            finally:
                if process.poll() is None:
                    # The controller owns separate SSH groups. Let it retire them.
                    process.terminate()
                    try:
                        process.communicate(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)
            return subprocess.CompletedProcess(
                process.args, process.returncode, output, errors
            )

    def readiness_controller(self, *, expected_resets, **env):
        reset_errors = (
            "worker-ready-timeout",
            "invalid-worker-ready",
            "worker-exit-timeout",
            "unexpected-worker-exit",
        )
        # Readiness subtests share one fixture directory.
        for name in (*reset_errors, "partial-ready", "resets.log"):
            (self.root / name).unlink(missing_ok=True)
        result = self.controller(**env)
        # A fixture error must not count as expected retry exhaustion.
        for error in reset_errors:
            if (self.root / error).exists():
                self.fail(f"{error}: {self.controller_progress()}")
        resets = self.root / "resets.log"
        completed = resets.read_bytes().count(b"\n") if resets.exists() else 0
        if completed != expected_resets:
            self.fail(
                f"partial readiness resets: expected {expected_resets}, got {completed}, "
                f"{self.controller_progress()}"
            )
        return result

    def guarded_controller(self, **env):
        bin_dir = self.root / "bin"
        fake_ssh = (bin_dir / "ssh").rename(bin_dir / "real-ssh")
        (bin_dir / "ssh").symlink_to(TOOLS / "cloudflare-ssh-command.sh")
        # Delay only the renderer. Shadowing python3 also starts a second
        # interpreter for every gh, ssh and systemctl fixture invocation.
        for helper in TOOLS.glob("cloudflare-ssh-*.sh"):
            (bin_dir / helper.name).symlink_to(helper)
        (bin_dir / "cloudflare-ssh-log.py").write_text(BLOCKED_DIAGNOSTICS)
        transport_state = self.root / "transport"
        transport_state.mkdir()
        return self.readiness_controller(
            expected_resets=1,
            METAL_HOSTS="metal-a.vm3.ai,metal-b.vm3.ai",
            RUNNER_TEMP=str(self.root),
            OKOU_CLOUDFLARE_SSH_REAL_SSH=str(fake_ssh),
            OKOU_CLOUDFLARE_SSH_SCRIPTS_DIR=str(bin_dir),
            FIXTURE_RENDERER=str(TOOLS / "cloudflare-ssh-log.py"),
            OKOU_CLOUDFLARE_SSH_STATE_DIR=str(transport_state),
            **env,
        )

    def owner(self, number=42, associated=True):
        return {
            "id": 10,
            "path": ".github/workflows/crates.yml",
            "event": "pull_request",
            "status": "in_progress",
            "head_sha": "a" * 40,
            "created_at": "2026-11-10T00:00:00Z",
            "head_branch": "reused",
            "head_repository": {"full_name": "okou-ai/okou"},
            "pull_requests": [{"number": number}] if associated else [],
        }

    def test_metadata_converges_but_cgroup_execution_stays_actionable(self):
        name = "vm0-runner-pr-42-test-systemd-reload-b.service"
        self.state(name, ActiveState="failed")
        result, payload = self.worker("inventory")
        self.assertIn("42", payload)
        result, payload = self.worker("cleanup", 42)
        self.assertEqual(payload["42"]["outcome"], "cleaned")
        result, payload = self.worker("inventory")
        self.assertEqual(payload, {})
        self.state(name, ControlGroup="/system.slice/fixture.service")
        self.resource(
            "sys/fs/cgroup/system.slice/fixture.service/cgroup.events",
            contents="populated 1\nfrozen 0\n",
        )
        result, payload = self.worker("inventory")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(payload["42"]["units"][0]["state"]["busy"])

    def test_image_unit_associates_exact_namespace_and_retires_execution(self):
        for number, digit in ((42, "a"), (420, "b")):
            identity = digit * 64
            name = f"vm0-ci-image-pr-{number}-{identity}.service"
            self.resource("run/systemd/transient/" + name)
            self.resource(f"var/lib/vm0-runner/bin/pr-{number}/runner")
            self.state(
                name,
                ActiveState="active",
                MainPID="123",
                Job="91",
            )
        result, payload = self.worker("cleanup", 42)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "cleaned")
        self.assertEqual(payload["42"]["units"], 1)
        result, payload = self.worker("inventory")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(set(payload), {"420"})
        self.assertTrue(payload["420"]["units"][0]["state"]["busy"])

    def test_unattributed_running_image_preserves_namespaces(self):
        self.state(
            "vm0-ci-image-" + "a" * 64 + ".service", ActiveState="active", MainPID="123"
        )
        resource = self.resource("var/lib/vm0-runner/bin/pr-42/runner")
        result = self.controller(RUNNER_PR_NUMBERS="42")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("image unit ownership unavailable", result.stderr)
        self.assertTrue(resource.exists())

    def test_unknown_stop_state_preserves_files_and_fails(self):
        unit = self.resource("etc/systemd/system/vm0-runner-pr-42-api.service")
        config = self.resource("var/lib/vm0-runner/runners/pr-42-api/config")
        result, payload = self.worker("cleanup", 42, STATE_ERROR="1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "unverified")
        self.assertTrue(unit.exists())
        self.assertTrue(config.exists())

    def test_unresolved_teardown_retains_command_errors_but_converged_pr_is_clean(self):
        name = "vm0-runner-pr-42-api.service"
        self.state(name, LoadState="loaded", ActiveState="failed")
        sibling = self.resource("etc/systemd/system/vm0-runner-pr-43-api.service")
        self.github(
            run_pages={
                "queued": [
                    [{"total_count": 1, "workflow_runs": []}],
                ]
            }
        )
        result = self.controller(MUTATION_ERROR="1")
        self.assertEqual(result.returncode, 1, result.stderr)
        records = [
            json.loads(line)
            for line in result.stdout.splitlines()
            if line.startswith("{")
        ]
        decisions = {record["pr"]: record for record in records if "pr" in record}
        failed = decisions[42]["hosts"]["metal-a"]
        self.assertEqual(failed["outcome"], "failed")
        self.assertIn("remaining", failed)
        self.assertIn("manager rejected reset-failed", json.dumps(failed))
        self.assertIn(
            {
                "operation": "reset-failed",
                "returncode": 1,
                "stderr": "manager rejected reset-failed",
            },
            failed["command_errors"],
        )
        converged = decisions[43]["hosts"]["metal-a"]
        self.assertEqual(converged["outcome"], "cleaned")
        self.assertFalse(sibling.exists())
        self.assertNotIn("command_errors", converged)

    def test_reload_failure_retains_completed_operations_without_claiming_success(self):
        unit = self.resource("etc/systemd/system/vm0-runner-pr-42-api.service")
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        result = self.controller(RELOAD_ERROR="1")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertFalse(unit.exists())
        self.assertFalse(config.exists())
        records = [
            json.loads(line)
            for line in result.stdout.splitlines()
            if line.startswith("{")
        ]
        decision = next(record for record in records if record.get("pr") == 42)
        self.assertEqual(decision["outcome"], "unverified")
        failed = decision["hosts"]["metal-a"]
        self.assertIn("manager rejected daemon-reload", failed["error"])
        self.assertEqual(failed["operation_result"]["outcome"], "cleaned")
        self.assertEqual(failed["operation_result"]["units"], 1)
        self.assertEqual(failed["operation_result"]["directories"], 1)
        result, payload = self.worker("cleanup", 42)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "already_absent")
        log = (self.root / "metal-a/systemctl.log").read_text()
        self.assertEqual(log.count('"daemon-reload"'), 2)

    def test_pending_systemd_job_is_not_an_empty_manager_record(self):
        name = "vm0-runner-pr-42-api.service"
        self.state(name, LoadState="loaded", Job="91")
        result, payload = self.worker("inventory")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("42", payload)
        result, payload = self.worker("cleanup", 42)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "cleaned")
        result, payload = self.worker("inventory")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload, {})

    def test_short_and_long_stop_jobs_complete_before_files_are_removed(self):
        delays = {}
        files = []
        for pr, delay in ((41, 1), (42, 96)):
            name = f"vm0-runner-pr-{pr}-1.service"
            files.append(self.resource(f"run/systemd/transient/{name}"))
            files.append(self.resource(f"var/lib/vm0-runner/runners/pr-{pr}/config"))
            self.state(name, ActiveState="active", MainPID="77")
            delays[name] = delay
        (self.root / "metal-a/stop-delays.json").write_text(json.dumps(delays))

        # Advance only the worker's standard clock; the real controller, worker,
        # files/locks and systemctl boundary run unchanged. No wall-clock wait.
        result = self.controller(STOP_CLOCK_STEP="12")
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        self.assertTrue(all(not file.exists() for file in files))
        decisions = {
            record["pr"]: record
            for line in result.stdout.splitlines()
            if line.startswith('{"pr":')
            if (record := json.loads(line)).get("pr")
        }
        for pr in (41, 42):
            self.assertEqual(decisions[pr]["outcome"], "cleaned")
            self.assertEqual(decisions[pr]["hosts"]["metal-a"]["outcome"], "cleaned")
        self.assertEqual(
            json.loads((self.root / "metal-a/stop-jobs.json").read_text()), {}
        )

    def test_stuck_stop_jobs_share_deadline_retain_resources_and_exit_one(self):
        delays = {}
        retained = []
        for pr in (41, 42, 43):
            name = f"vm0-runner-pr-{pr}-1.service"
            unit = self.resource(f"run/systemd/transient/{name}")
            config = self.resource(f"var/lib/vm0-runner/runners/pr-{pr}/config")
            self.state(name, ActiveState="active", MainPID="77")
            delays[name] = 1 if pr == 43 else None
            if pr != 43:
                retained.extend((unit, config))
                retained.append(
                    self.resource(f"var/lib/vm0-runner/groups/vm0/test-pr-{pr}/config")
                )
        (self.root / "metal-a/stop-delays.json").write_text(json.dumps(delays))

        result = self.controller(STOP_CLOCK_STEP="60")
        self.assertEqual(result.returncode, 1, result.stderr + result.stdout)
        self.assertTrue(all(file.exists() for file in retained))
        decisions = {
            record["pr"]: record
            for line in result.stdout.splitlines()
            if line.startswith('{"pr":')
            if (record := json.loads(line)).get("pr")
        }
        for pr in (41, 42):
            self.assertEqual(
                decisions[pr]["outcome"], "failed", result.stderr + result.stdout
            )
            failed = decisions[pr]["hosts"]["metal-a"]
            self.assertEqual(failed["error"], "service execution remains after stop")
            state = failed["remaining"]["units"][0]["state"]
            self.assertEqual(state["ActiveState"], "deactivating")
            self.assertTrue(state["busy"])
            self.assertEqual(state["Job"], "91")
        self.assertEqual(decisions[43]["outcome"], "cleaned")
        self.assertFalse(config.exists())
        self.assertFalse(unit.exists())
        # Two stuck namespaces consume one 330s budget, plus one clock step.
        self.assertLessEqual(float((self.root / "metal-a/clock").read_text()), 390)

    def test_cleanup_retains_files_until_cgroup_execution_drains(self):
        name = "vm0-runner-pr-42-api.service"
        unit = self.resource(f"etc/systemd/system/{name}")
        config = self.resource("var/lib/vm0-runner/runners/pr-42-api/config")
        self.state(name, ControlGroup="/system.slice/fixture.service")
        self.resource(
            "sys/fs/cgroup/system.slice/fixture.service/cgroup.events",
            contents="populated 1\nfrozen 0\n",
        )
        # systemctl records both files before each post-stop reply and drains
        # the cgroup only after the second snapshot.
        result = self.controller(
            DRAIN_FILES=json.dumps({"unit": str(unit), "config": str(config)})
        )
        observations = self.root / "metal-a/drain.log"
        progress = self.controller_progress()
        self.assertTrue(observations.exists(), f"No post-stop observation: {progress}")
        self.assertEqual(
            [json.loads(line) for line in observations.read_text().splitlines()],
            [{"unit": True, "config": True}] * 2,
            progress,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(unit.exists())
        self.assertFalse(config.exists())

    def test_symlink_resource_does_not_delete_external_target(self):
        target = self.root / "external"
        target.mkdir()
        precious = target / "keep"
        precious.write_text("keep")
        root = self.root / "metal-a/var/lib/vm0-runner/runners"
        root.mkdir(parents=True)
        (root / "pr-42").symlink_to(target, target_is_directory=True)
        result, payload = self.worker("cleanup", 42)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "cleaned")
        self.assertEqual(precious.read_text(), "keep")

    def test_unsafe_image_admission_path_fails_only_its_namespace(self):
        target = self.root / "external-image"
        target.mkdir()
        marker = target / (".image-owner-" + "a" * 64)
        marker.touch()
        root = self.root / "metal-a/var/lib/vm0-runner/bin"
        root.mkdir(parents=True)
        (root / "pr-42-image-1234").symlink_to(target, target_is_directory=True)
        sibling = self.resource("var/lib/vm0-runner/stripe/pr-43/config")

        result, payload = self.worker("cleanup", 42, 43)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "failed")
        self.assertIn("resource ancestor is a symlink", payload["42"]["error"])
        self.assertTrue(marker.is_file())
        self.assertEqual(payload["43"]["outcome"], "cleaned")
        self.assertFalse(sibling.exists())

    def test_initial_inventory_failure_preserves_image_revocation_failure(self):
        marker = self.resource("external-image/.image-owner-" + "a" * 64)
        sibling_marker = self.resource(
            "var/lib/vm0-runner/bin/pr-43-image-1234/.image-owner-" + "b" * 64
        )
        (sibling_marker.parent.parent / "pr-42-image-1234").symlink_to(
            marker.parent, target_is_directory=True
        )
        unit = self.resource("etc/systemd/system/vm0-runner-pr-43.service")
        legacy = "vm0-ci-image-" + "c" * 64 + ".service"
        self.resource("run/systemd/transient/" + legacy)
        self.state(legacy, ActiveState="active", MainPID="123")

        result, payload = self.worker("cleanup", 42, 43)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "failed")
        self.assertIn("resource ancestor is a symlink", payload["42"]["error"])
        self.assertTrue(marker.is_file())
        self.assertEqual(payload["43"]["outcome"], "unverified")
        self.assertIn("image unit ownership unavailable", payload["43"]["error"])
        self.assertFalse(sibling_marker.exists())
        self.assertTrue(unit.exists())

    @unittest.skipIf(os.getuid() == 0, "requires normal filesystem permissions")
    def test_permission_failure_keeps_resource_and_other_pr_progresses(self):
        unit = self.resource("etc/systemd/system/vm0-runner-pr-42-api.service")
        config = self.resource("var/lib/vm0-runner/stripe/pr-43/config")
        unit.parent.chmod(0o500)
        self.addCleanup(unit.parent.chmod, 0o700)
        result, payload = self.worker("cleanup", 42, 43)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "failed")
        self.assertIn("Permission denied", payload["42"]["error"])
        self.assertIn("remaining", payload["42"])
        self.assertEqual(payload["43"]["outcome"], "cleaned")
        self.assertTrue(unit.exists())
        self.assertFalse(config.exists())

    def test_controller_batches_and_repeat_has_no_empty_teardown(self):
        files = [
            self.resource(f"var/lib/vm0-runner/stripe/pr-{n}/config")
            for n in range(41, 50)
        ]
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(all(not file.exists() for file in files))
        self.assertIn('"cleaned": 9', result.stdout)
        log = (self.root / "github.log").read_text()
        # This is the external request budget, not a pin to task ordering:
        # Nine namespaces require at most two stabilized status scans per batch.
        self.assertLessEqual(log.count("/actions/runs"), 20)
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('"cleaned"', result.stdout)

    def test_disappeared_run_is_rechecked_before_cleanup(self):
        unrelated = {**self.owner(99), "id": 20}
        complete = [{"total_count": 1, "workflow_runs": [unrelated]}]
        initial = [{"total_count": 2, "workflow_runs": [self.owner(), unrelated]}]
        for status in ("queued", "completed", None, "unknown", "wrong_identity"):
            with self.subTest(status=status):
                config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
                refreshed = {**self.owner(), "status": status}
                if status == "wrong_identity":
                    refreshed.update(id=11, status="queued")
                self.github(
                    run_pages={"in_progress": [initial, complete]},
                    run_details={"10": refreshed} if status else {},
                )
                result = self.controller()
                self.assertEqual(
                    result.returncode,
                    int(status not in {"queued", "completed"}),
                    result.stderr,
                )
                self.assertEqual(config.exists(), status != "completed")
                outcome = {
                    "queued": "deferred_owner",
                    "completed": "cleaned",
                    None: "unverified",
                    "unknown": "unverified",
                    "wrong_identity": "unverified",
                }[status]
                self.assertIn(f'"{outcome}": 1', result.stdout)

    def test_duplicate_pages_with_count_drift_keep_only_the_owned_namespace(self):
        owned = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        unrelated = self.resource("var/lib/vm0-runner/stripe/pr-43/config")
        owner = self.owner(42)
        self.github(
            run_pages={
                "in_progress": [
                    [
                        {"total_count": 3, "workflow_runs": [owner]},
                        {"total_count": 3, "workflow_runs": [owner]},
                    ]
                ]
            },
        )
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(owned.exists())
        self.assertFalse(unrelated.exists())
        decisions = {
            record["pr"]: record
            for line in result.stdout.splitlines()
            if line.startswith('{"pr":')
            if (record := json.loads(line)).get("pr")
        }
        self.assertEqual(decisions[42]["outcome"], "deferred_owner")
        self.assertEqual(decisions[42]["runs"], [10])
        self.assertEqual(decisions[43]["outcome"], "cleaned")
        self.assertEqual(decisions[43]["hosts"]["metal-a"]["outcome"], "cleaned")
        self.assertEqual(decisions[43]["hosts"]["metal-b"]["outcome"], "already_absent")

    def test_repeatedly_missing_owner_is_retained_across_changing_sweeps(self):
        configs = [
            self.resource(f"var/lib/vm0-runner/stripe/pr-{number}/config")
            for number in (42, 43)
        ]
        first = self.owner()
        second = {**self.owner(43), "id": 20}
        self.github(
            run_pages={
                "in_progress": [
                    [{"total_count": 1, "workflow_runs": [first]}],
                    [{"total_count": 1, "workflow_runs": [second]}],
                ]
            },
            run_details={"10": {**first, "status": "queued"}},
        )
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(all(config.exists() for config in configs))
        records = [
            json.loads(line)
            for line in result.stdout.splitlines()
            if line.startswith('{"pr":')
        ]
        decisions = {record["pr"]: record for record in records}
        self.assertEqual(decisions[42]["outcome"], "deferred_owner")
        self.assertEqual(decisions[42]["runs"], [10])
        self.assertEqual(decisions[43]["outcome"], "deferred_owner")
        self.assertEqual(decisions[43]["runs"], [20])

    def test_selected_owner_churn_is_bounded_and_retains_resources(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        runs = [{**self.owner(), "id": run_id} for run_id in (10, 20, 30, 40)]
        self.github(
            run_pages={
                "in_progress": [
                    [{"total_count": 1, "workflow_runs": [run]}] for run in runs
                ]
            },
            run_details={
                str(run["id"]): {**run, "status": "completed"} for run in runs
            },
        )
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"unverified": 1', result.stdout)
        self.assertIn("selected owner discovery did not stabilize", result.stdout)

    def test_search_cap_on_later_sweep_retains_resources(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        self.github(
            run_pages={
                "queued": [
                    [{"total_count": 0, "workflow_runs": []}],
                    [{"total_count": 1000, "workflow_runs": []}],
                ]
            }
        )
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"unverified": 1', result.stdout)

    def test_capped_owner_search_retains_unlisted_owner_resources(self):
        newest = [
            {**self.owner(number=100 + index), "id": 2000 - index}
            for index in range(1000)
        ]
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        pages = [
            {"total_count": 999, "workflow_runs": newest[offset : offset + 100]}
            for offset in range(0, 1000, 100)
        ]
        self.github(run_pages={"in_progress": [pages]})
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"unverified": 1', result.stdout)

    def test_unrelated_run_churn_does_not_block_selected_namespace(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        self.github(runs=[self.owner(99)], churn=True)
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(config.exists())

    def test_reused_branch_resolves_new_pr_and_cleans_old_namespace(self):
        configs = [
            self.resource(f"var/lib/vm0-runner/stripe/pr-{number}/config")
            for number in range(41, 50)
        ]
        self.github(runs=[self.owner(associated=False)], associated=[99])
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(all(not config.exists() for config in configs))
        self.assertEqual((self.root / "github.log").read_text().count("/commits/"), 1)

    def test_run_listing_only_a_later_pr_on_the_same_branch(self):
        run = {**self.owner(99), "created_at": "2026-10-01T12:00:00Z"}
        for sha, outcome in (("a", "deferred_owner"), ("b", "unverified")):
            with self.subTest(outcome=outcome):
                self.github(
                    runs=[run],
                    pulls={
                        42: {
                            "headRefOid": sha * 40,
                            "closedAt": "2026-10-01T13:00:00Z",
                        },
                        99: {"createdAt": "2026-10-01T14:00:00Z"},
                    },
                )
                older = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
                later = self.resource("var/lib/vm0-runner/stripe/pr-99/config")
                result = self.controller()
                self.assertTrue(older.exists(), result.stdout + result.stderr)
                self.assertFalse(later.exists(), result.stdout + result.stderr)
                self.assertEqual(
                    json.loads(result.stdout.splitlines()[0])["outcome"], outcome
                )
                self.assertEqual(result.returncode, int(outcome == "unverified"))

    def test_owner_api_failure_retains_resources(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        self.github(api_error=True)
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"unverified": 1', result.stdout)

    def closed_head(self, number=42):
        return {
            "number": number,
            "created_at": "2026-10-01T00:00:00Z",
            "closed_at": "2026-10-02T00:00:00Z",
            "head": {
                "repo": {"full_name": "okou-ai/okou"},
                "ref": "reused",
                "sha": "a" * 40,
            },
        }

    def preview_owner(self, **fields):
        return {
            **self.owner(),
            "created_at": "2026-10-01T12:00:00Z",
            "path": ".github/workflows/turbo.yml",
            **fields,
        }

    def preview_progress(self):
        # Report only fixture counts and ready state, never raw arguments or secrets.
        log = self.root / "github.log"
        lines = log.read_text().splitlines() if log.exists() else []
        cancellations = sum(
            1
            for line in lines
            if any(arg.endswith("/cancel") for arg in json.loads(line))
        )
        deleted = self.root / "deleted"
        deleted_count = deleted.read_bytes().count(b"\n") if deleted.exists() else 0
        output = self.root / "output"
        ready = output.exists() and output.read_text().strip() == "ready=true"
        return (
            f"github={len(lines)}, cancellations={cancellations}, "
            f"deleted={deleted_count}, ready={ready}"
        )

    def preview(self, *args, merged=False, dry_run=False, **data):
        pull = {**self.closed_head(), "merged": merged}
        pulls = {42: {"headRefOid": pull["head"]["sha"]}}
        if merged:
            pulls[42]["state"] = "MERGED"
        pulls.update(data.pop("pulls", {}))
        self.github(
            preview=True,
            pulls=pulls,
            head_pages=data.pop("head_pages", [[pull]]),
            **data,
        )
        event = self.root / "close.json"
        event.write_text(json.dumps({"action": "closed", "pull_request": pull}))
        log = self.root / "github.log"
        output = self.root / "output"
        deleted = self.root / "deleted"
        for path in (log, output, deleted):
            path.write_text("")
        script = "cleanup-neon.py" if args else "settle-pr-ci.py"
        with subprocess.Popen(
            [sys.executable, "-SB", str(TOOLS / script), *args],
            env={
                **self.env,
                "GITHUB_EVENT_NAME": "schedule"
                if "--stale" in args
                else "pull_request_target",
                "GITHUB_EVENT_PATH": str(event),
                "GITHUB_OUTPUT": str(output),
                "NEON_PROJECT_ID": "test",
                "DRY_RUN": str(dry_run).lower(),
            },
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ) as process:
            try:
                stdout, stderr = process.communicate(timeout=15)
            except subprocess.TimeoutExpired:
                process.terminate()
                try:
                    process.communicate(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
                raise self.failureException(
                    f"{script} timed out: {self.preview_progress()}"
                ) from None
            except BaseException:
                process.kill()
                process.wait(timeout=5)
                raise
            result = subprocess.CompletedProcess(
                process.args, process.returncode, stdout, stderr
            )
        self.cancellations = [
            arg
            for line in log.read_text().splitlines()
            for arg in json.loads(line)
            if arg.endswith("/cancel")
        ]
        self.ready = output.read_text().strip() == "ready=true"
        self.deleted = deleted.read_text().splitlines()
        return result

    def test_close_cancels_exact_pr_ci_and_drains_late_arrivals(self):
        run = self.preview_owner(pull_requests=[])
        late = self.preview_owner(
            id=11, status="queued", path=".github/workflows/android.yml"
        )
        unrelated = self.preview_owner(
            id=12, head_branch="other", pull_requests=[{"number": 99}]
        )
        result = self.preview(runs=[run, unrelated], late_runs=[late])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.ready)
        self.assertEqual(
            self.cancellations,
            [
                "repos/okou-ai/okou/actions/runs/10/cancel",
                "repos/okou-ai/okou/actions/runs/11/cancel",
            ],
        )

    def test_closed_pr_never_cancels_merge_groups_or_merged_checks(self):
        group = self.preview_owner(
            id=20, event="merge_group", head_branch="gh-readonly-queue/main/pr-42-abc"
        )
        for merged in (True, False):
            runs = [group, self.preview_owner()] if merged else [group]
            result = self.preview(merged=merged, runs=runs)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertTrue(self.ready)
            self.assertFalse(self.cancellations)
            self.assertIn("/actions/runs/20", (self.root / "github.log").read_text())

    def test_close_does_not_cancel_ambiguous_or_reused_branches(self):
        other = self.closed_head(99)
        other["head"]["sha"] = "b" * 40
        for fields in (
            {
                "runs": [self.preview_owner()],
                "head_pages": [[self.closed_head()], [other]],
            },
            {"runs": [self.preview_owner(pull_requests=[{"number": 99}])]},
            {"runs": [self.preview_owner(head_repository={"full_name": "fork/okou"})]},
            {"runs": [self.preview_owner(head_sha="b" * 40)]},
            {"runs": [self.preview_owner(created_at="2026-10-03T00:00:00Z")]},
        ):
            with self.subTest(fields=fields):
                result = self.preview(**fields)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertTrue(self.ready)
                self.assertFalse(self.cancellations)

    def test_reopen_during_discovery_prevents_cancellation_and_cleanup(self):
        result = self.preview(runs=[self.preview_owner()], reopen_during_owners=42)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(self.ready)
        self.assertFalse(self.cancellations)

    def test_close_keeps_resources_on_failed_or_unverified_cancellation(self):
        for code in (202, 409, 403):
            with self.subTest(code=code):
                result = self.preview(runs=[self.preview_owner()], cancel_status=code)
                self.assertEqual(len(self.cancellations), 1)
                self.assertEqual(self.ready, code != 403, result.stderr)
                self.assertEqual(result.returncode == 0, self.ready)
        result = self.preview(runs=[self.preview_owner()], fail_completion_read=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.ready)
        self.assertEqual(len(self.cancellations), 1)
        result = self.preview(runs=[self.preview_owner()], api_error=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.ready)
        self.assertFalse(self.cancellations)

    def test_hyperdrive_sweep_rechecks_ci_under_the_deployment_lock(self):
        node = self.root / "bin/node"
        node.write_text(
            """#!/bin/sh
set -eu
case "$2" in
  list-previews) echo '{"42":"active","43":"open","44":"idle","45":"fork"}' ;;
  cleanup) echo "$JOB_REF $EXPECTED_HYPERDRIVE_ID" >> "$FIXTURE/deleted" ;;
  *) exit 1 ;;
esac
"""
        )
        node.chmod(0o755)
        output = self.root / "plan"
        deleted = self.root / "deleted"
        command = [sys.executable, "-SB", str(TOOLS / "cleanup-api-worker.py")]
        env = {**self.env, "GITHUB_OUTPUT": str(output)}
        self.github(
            runs=[self.preview_owner()],
            pulls={
                43: {"state": "OPEN"},
                44: {"state": "MERGED", "headRefName": "idle"},
                45: {"headRepository": {"nameWithOwner": "fork/okou"}},
            },
        )
        subprocess.run([*command, "--plan"], env=env, check=True)
        plan = json.loads(output.read_text().removeprefix("previews="))
        self.assertEqual([item["number"] for item in plan], [44])
        env.update(
            EXPECTED_CLOSED_AT=plan[0]["closedAt"],
            EXPECTED_HYPERDRIVE_ID=plan[0]["id"],
        )
        command.extend(["--pr", "44"])
        self.github(runs=[self.owner(44)])
        subprocess.run(command, env={**env, "DRY_RUN": "false"}, check=True)
        self.github(pulls={44: {"state": "OPEN"}})
        subprocess.run(command, env={**env, "DRY_RUN": "false"}, check=True)
        self.github()
        subprocess.run(command, env={**env, "DRY_RUN": "true"}, check=True)
        self.assertFalse(deleted.exists())
        subprocess.run(command, env={**env, "DRY_RUN": "false"}, check=True)
        self.assertEqual(deleted.read_text().splitlines(), ["pr-44 idle"])

    def test_neon_sweep_preserves_open_active_unverified_and_non_pr_branches(self):
        names = ["pr-42", "pr-43", "pr-44", "pr-45", "pr-46", "staging", "pr-45-copy"]
        (self.root / "branches.json").write_text(
            json.dumps(
                [{"name": f"preview/{name}", "id": f"br-{name}"} for name in names]
            )
        )
        for dry_run in (True, False):
            result = self.preview(
                "--stale",
                dry_run=dry_run,
                runs=[self.preview_owner()],
                pulls={
                    43: {"state": "OPEN"},
                    44: {"headRefName": "other"},
                    45: {"headRefName": "merged", "state": "MERGED"},
                    46: {"headRefOid": "b" * 40},
                },
                reopen_during_owners=44,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.deleted, [] if dry_run else ["br-pr-45"])
            self.assertFalse(self.cancellations)

    def test_neon_sweep_checks_for_new_owners_between_deletions(self):
        (self.root / "branches.json").write_text(
            json.dumps(
                [
                    {"name": "preview/pr-42", "id": "br-42"},
                    {"name": "preview/pr-43", "id": "br-43"},
                ]
            )
        )
        # A merge-group run starts while the first deletion is in flight.
        late = self.preview_owner(
            event="merge_group", head_branch="gh-readonly-queue/main/pr-43-abc"
        )
        result = self.preview(
            "--stale", pulls={43: {"state": "MERGED"}}, late_runs=[late]
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.deleted, ["br-42"])
        self.assertFalse(self.cancellations)

    def test_neon_close_only_deletes_the_current_close_events_branch(self):
        (self.root / "branches.json").write_text(
            json.dumps(
                [
                    {"name": "preview/pr-42", "id": "br-owned"},
                    {"name": "preview/pr-420", "id": "br-other"},
                ]
            )
        )
        for change in ({}, {"state": "OPEN"}, {"closedAt": "2026-10-03T00:00:00Z"}):
            result = self.preview("--branch", "pr-42", pulls={42: change})
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.deleted, [] if change else ["br-owned"])
        late = self.preview_owner(
            event="merge_group", head_branch="gh-readonly-queue/main/pr-42-abc"
        )
        result = self.preview("--branch", "pr-42", merged=True, runs=[late])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(self.deleted)
        self.assertFalse(self.cancellations)
        result = self.preview("--branch", "pr-420")
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.deleted)

    def test_close_finds_active_owner_even_outside_target(self):
        owner = {
            **self.owner(associated=False),
            "path": ".github/workflows/runner-image.yml",
            "created_at": "2026-10-01T12:00:00Z",
        }
        self.github(
            runs=[owner],
            pulls={43: {"state": "MERGED", "headRefName": "docs"}},
            head_pages=[[self.closed_head()]],
        )
        owned = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        unrelated = self.resource("var/lib/vm0-runner/stripe/pr-43/config")
        result = self.controller(RUNNER_PR_NUMBERS="42")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(
            json.loads(result.stdout.splitlines()[0]),
            {"pr": 42, "outcome": "deferred_owner", "runs": [10]},
        )
        self.assertTrue(owned.exists())
        result = self.controller(RUNNER_PR_NUMBERS="43")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertFalse(unrelated.exists())

    def test_scheduled_sweep_distinguishes_reused_and_overlapping_heads(self):
        for host in ("metal-a", "metal-b"):
            (self.root / host / "var/lock").mkdir(parents=True)
        owner = {
            **self.owner(associated=False),
            "path": ".github/workflows/turbo.yml",
            "created_at": "2026-10-01T12:00:00Z",
        }
        earlier = {**self.closed_head(41), "closed_at": "2026-10-01T11:59:59Z"}
        self.github(
            runs=[owner],
            pulls={41: {"closedAt": earlier["closed_at"]}, 43: {"headRefName": "docs"}},
            head_pages=[[earlier], [self.closed_head()]],
        )
        configs = {
            n: self.resource(f"var/lib/vm0-runner/stripe/pr-{n}/config")
            for n in (41, 42, 43)
        }
        result = self.controller("--maintain-hosts")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual([n for n, path in configs.items() if path.exists()], [42])
        self.assertIn('"deferred_owner": 1', result.stdout)
        self.assertIn('"cleaned": 2', result.stdout)

    def test_unproven_head_preserves_only_possible_owner(self):
        owner = {**self.owner(associated=False), "created_at": "2026-10-01T12:00:00Z"}
        other = self.closed_head(99)
        mismatches = [
            {**other, "head": {**other["head"], **change}}
            for change in (
                {"repo": {"full_name": "okou-ai/another"}},
                {"ref": "different"},
                {"sha": "b" * 40},
            )
        ]
        self.github(
            runs=[owner],
            pulls={
                42: {"headRefName": "renamed"},
                43: {"headRefName": "docs", "closedAt": "2026-10-01T11:59:59Z"},
            },
            head_pages=[mismatches + [{**other, "created_at": "2026-10-01T12:00:01Z"}]],
        )
        possible = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        unrelated = self.resource("var/lib/vm0-runner/stripe/pr-43/config")
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(possible.exists())
        self.assertFalse(unrelated.exists())
        self.assertIn("owner association unresolved for run 10, PR #42", result.stdout)

    def test_scheduled_sweep_rechecks_owners_seen_before_their_batch(self):
        for host in ("metal-a", "metal-b"):
            (self.root / host / "var/lock").mkdir(parents=True)
        owner = {**self.owner(associated=False), "created_at": "2026-10-01T12:00:00Z"}
        first = [{"total_count": 1, "workflow_runs": [owner]}]
        changed = {**owner, "pull_requests": [{"number": 99}]}
        for status, outcome in (
            ("in_progress", "deferred_owner"),
            ("queued", "deferred_owner"),
            ("completed", "cleaned"),
            ("unknown", "unverified"),
        ):
            with self.subTest(status=status):
                later = [changed] if status == "in_progress" else []
                self.github(
                    pulls={n: {"headRefName": f"other-{n}"} for n in range(41, 49)},
                    head_pages=[[self.closed_head(49)]],
                    run_pages={
                        "in_progress": [
                            first,
                            first,
                            [{"total_count": len(later), "workflow_runs": later}],
                        ]
                    },
                    run_details={"10": {**changed, "status": status}},
                )
                configs = {
                    n: self.resource(f"var/lib/vm0-runner/stripe/pr-{n}/config")
                    for n in range(41, 50)
                }
                result = self.controller("--maintain-hosts")
                self.assertEqual(
                    result.returncode,
                    int(outcome == "unverified"),
                    result.stdout + result.stderr,
                )
                decisions = {
                    record["pr"]: record["outcome"]
                    for line in result.stdout.splitlines()
                    if line.startswith('{"pr":')
                    and (record := json.loads(line)).get("pr")
                }
                self.assertEqual(decisions[49], outcome)
                self.assertEqual(
                    [n for n, path in configs.items() if path.exists()],
                    [] if status == "completed" else [49],
                )

    def test_head_lookup_error_cannot_authorize_cleanup(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        self.github(
            runs=[self.owner(associated=False)], associated=[99], head_error=True
        )
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"unverified": 1', result.stdout)

    def test_missing_run_rechecks_possible_concurrent_owner(self):
        owner = {**self.owner(associated=False), "created_at": "2026-10-01T12:00:00Z"}
        changed = self.closed_head(42)
        changed["head"]["sha"] = "b" * 40
        self.github(
            head_pages=[[changed, self.closed_head(99)]],
            run_pages={
                "in_progress": [
                    [{"total_count": 1, "workflow_runs": [owner]}],
                    [{"total_count": 0, "workflow_runs": []}],
                ]
            },
            run_details={
                "10": {**owner, "status": "queued", "pull_requests": [{"number": 99}]}
            },
        )
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn("owner association unresolved for run 10, PR #42", result.stdout)

    def test_active_run_cannot_drop_a_recovered_owner_when_pr_list_changes(self):
        run = {**self.owner(associated=False), "created_at": "2026-10-01T12:00:00Z"}
        first = {"total_count": 1, "workflow_runs": [run]}
        later = {
            "total_count": 1,
            "workflow_runs": [{**run, "pull_requests": [{"number": 99}]}],
        }
        for source, scans in (
            ("sweeps", [[first], [later]]),
            ("pages", [[first, later]]),
        ):
            with self.subTest(source=source):
                self.github(
                    head_pages=[[self.closed_head()]],
                    run_pages={"in_progress": scans},
                )
                config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
                result = self.controller()
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertTrue(config.exists())
                self.assertEqual(
                    json.loads(result.stdout.splitlines()[0]),
                    {"pr": 42, "outcome": "deferred_owner", "runs": [10]},
                )

    def test_historical_run_ambiguity_is_not_overridden_by_new_commit_association(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        owner = self.owner(associated=False)
        owner["created_at"] = "2026-10-01T12:00:00Z"
        owner["head_branch"] = "branch-before-rename"
        self.github(runs=[owner], associated=[99])
        result = self.controller()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"unverified": 1', result.stdout)

    def test_reopened_during_owner_discovery_keeps_resources(self):
        reopened = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        closed = self.resource("var/lib/vm0-runner/stripe/pr-43/config")
        self.github(reopen_during_owners=42)
        result = self.controller()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(reopened.exists())
        self.assertFalse(closed.exists())
        self.assertIn('"skipped_open": 1', result.stdout)

    def test_dry_run_and_missing_host_preserve_resources(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        result = self.controller("--maintain-hosts", DRY_RUN="true")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn('"candidates": [42]', result.stdout)
        for host in ("metal-a", "metal-b"):
            self.assertEqual((self.root / host / "ssh.log").read_text(), "inventory\n")
        result = self.controller(OFFLINE="metal-b")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertEqual((self.root / "metal-a/ssh.log").read_text(), "inventory\n" * 2)
        self.assertEqual((self.root / "metal-b/ssh.log").read_text(), "inventory\n" * 3)

    def test_full_sweep_releases_only_expired_cutoff_blocks(self):
        methods = self.root / "metal-a" / "var/lock"
        record = "2000-01-01T00:00:00Z\n"
        for number in (42, 43, 44, 45):
            self.resource(
                f"var/lock/vm0-runner-lifecycle-pr-{number}.lock", contents=record
            )
        expired, busy, recent, future = [
            methods / f"vm0-runner-lifecycle-pr-{n}.lock" for n in (42, 43, 44, 45)
        ]
        future.write_text("2099-01-01T00:00:00Z\n")
        for entry in (expired, busy, future):
            os.utime(entry, (1, 1))
        (self.root / "metal-b/var/lock").mkdir(parents=True)
        with expired.open() as descriptor, busy.open() as held:
            inode = os.fstat(descriptor.fileno()).st_ino
            fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = self.controller("--maintain-hosts")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(descriptor.read(), "")
        self.assertEqual(expired.stat().st_ino, inode)
        self.assertEqual(busy.read_text(), record)
        self.assertEqual(recent.read_text(), record)
        self.assertEqual(future.read_text(), "2099-01-01T00:00:00Z\n")
        for host in ("metal-a", "metal-b"):
            self.assertEqual(
                (self.root / host / "ssh.log").read_text(),
                "maintain-host\ninventory\n",
            )

    def test_full_sweep_removes_only_retired_staging_runtime_directories(self):
        runners = "/var/lib/vm0-runner/runners"
        names = {
            reason: f"staging-{index:012x}"
            for index, reason in enumerate(
                (
                    "retired",
                    "binary",
                    "service",
                    "lifecycle",
                    "base",
                    "workspace",
                    "mount",
                    "recent",
                )
            )
        }
        paths = {
            reason: self.resource(f"{runners}/{name}/runner.yaml").parent
            for reason, name in names.items()
        }
        other = self.resource(f"{runners}/staging-test/runner.yaml").parent
        self.resource(f"var/lib/vm0-runner/bin/{names['binary']}/runner")
        self.resource(f"{runners}/{names['workspace']}/workspaces/test/home.ext4")
        self.state(
            "vm0-runner-staging-1.service",
            LoadState="loaded",
            ActiveState="active",
            MainPID="123",
            ExecStart=f"{{ path=/obsolete/runner ; argv[]=/obsolete/runner start --config {runners}/{names['service']}/runner.yaml ; }}",
        )
        self.state(
            "vm0-runner-staging-test-systemd-reload-a.service",
            LoadState="not-found",
            ActiveState="failed",
        )
        self.resource(
            "proc/self/mountinfo",
            contents=f"24 1 0:22 / {runners}/{names['mount']}/workspaces rw - tmpfs tmpfs rw\n",
        )
        other_host = self.resource(
            f"{runners}/{names['retired']}/runner.yaml", host="metal-b"
        ).parent
        self.resource("proc/self/mountinfo", host="metal-b", contents="")
        (self.root / "metal-b/var/lock").mkdir(parents=True)
        lifecycle = self.resource(
            f"var/lock/vm0-runner-lifecycle-{names['lifecycle']}.lock"
        )
        digest = hashlib.sha256(os.fsencode(paths["base"])).hexdigest()
        base = self.resource(f"var/lib/vm0-runner/locks/base-dir-{digest}.lock")
        for reason, path in paths.items():
            if reason != "recent":
                os.utime(path, (1, 1))
        os.utime(other_host, (1, 1))
        os.utime(other, (1, 1))

        with lifecycle.open() as lifecycle_lock, base.open() as base_lock:
            for lock in (lifecycle_lock, base_lock):
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = self.controller("--maintain-hosts")

        self.assertEqual(result.returncode, 0, result.stderr)
        for reason, path in paths.items():
            self.assertEqual(path.exists(), reason != "retired", reason)
        self.assertFalse(other_host.exists())
        self.assertTrue(other.exists())
        for host in ("metal-a", "metal-b"):
            self.assertIn(
                f"Metal staging on {host}: 1 retired directories removed", result.stderr
            )

    def test_bad_staging_inventory_preserves_staging_and_allows_pr_cleanup(self):
        staging = self.resource(
            "var/lib/vm0-runner/runners/staging-012345abcdef/runner.yaml"
        ).parent
        pr = self.resource("var/lib/vm0-runner/runners/pr-42/runner.yaml")
        os.utime(staging, (1, 1))
        for host in ("metal-a", "metal-b"):
            (self.root / host / "var/lock").mkdir(parents=True)

        result = self.controller("--maintain-hosts", STAGING_STATE_ERROR="metal-a")

        self.assertEqual(result.returncode, 1)
        self.assertIn("Staging Runner cleanup unverified on metal-a", result.stderr)
        self.assertTrue(staging.exists())
        self.assertFalse(pr.exists())

    def test_targeted_sweep_writes_close_record_without_maintenance(self):
        result = self.controller("--maintain-hosts", RUNNER_PR_NUMBERS="42")
        self.assertEqual(result.returncode, 0, result.stderr)
        for host in ("metal-a", "metal-b"):
            self.assertEqual(
                (self.root / host / "ssh.log").read_text(), "inventory\nsession\n"
            )
            self.assertEqual(
                (
                    self.root / host / "var/lock/vm0-runner-lifecycle-pr-42.lock"
                ).read_text(),
                "2026-10-02T00:00:00Z\n",
            )

    def test_cutoff_enospc_reports_path_and_preserves_resources(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        result = self.controller(RUNNER_PR_NUMBERS="42", CUTOFF_ENOSPC="metal-a")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(config.exists())
        self.assertIn("write PR closure cutoff", result.stderr)
        self.assertIn("metal-a/var/lock/vm0-runner-lifecycle-pr-42.lock", result.stderr)
        self.assertIn("[Errno 28]", result.stderr)

    def test_maintenance_grows_exact_tmpfs_preserving_options(self):
        host_root = self.root / "metal-a"
        mount = host_root / "run/lock"
        mount.mkdir(parents=True)
        (host_root / "var").mkdir()
        (host_root / "var/lock").symlink_to("../run/lock")
        host = runpy.run_path(str(TOOLS / "cleanup-metal-resources.py"))["Host"](
            host_root
        )
        small = SimpleNamespace(f_blocks=1280, f_frsize=4096, f_bavail=0)
        large = SimpleNamespace(f_blocks=32768, f_frsize=4096, f_bavail=31488)
        calls = []

        def command(*args):
            calls.append(args)
            return SimpleNamespace(
                stdout=json.dumps(
                    {
                        "filesystems": [
                            {
                                "target": str(mount),
                                "fstype": "tmpfs",
                                "vfs-options": "rw,nosuid,nodev,noexec,relatime",
                            }
                        ]
                    }
                )
            )

        with (
            patch("os.statvfs", side_effect=[small, large, large]),
            patch.dict(host.maintain_locks.__globals__, command=command),
        ):
            report = host.maintain_locks()
        self.assertEqual(
            calls,
            [
                (
                    "findmnt",
                    "--json",
                    "--mountpoint",
                    str(mount),
                    "--output",
                    "TARGET,FSTYPE,VFS-OPTIONS",
                ),
                (
                    "mount",
                    "-t",
                    "tmpfs",
                    "-o",
                    "remount,rw,nosuid,nodev,noexec,relatime,size=134217728",
                    "tmpfs",
                    str(mount),
                ),
            ],
        )
        self.assertEqual(
            report,
            {"capacity_bytes": 134217728, "available_bytes": 128974848, "expired": 0},
        )

    def test_inventory_recovers_single_disconnect_before_cleanup(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        result = self.controller(INVENTORY_FAILURE="reset-once")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(config.exists())
        self.assertIn('"cleaned": 1', result.stdout)
        self.assertEqual(
            (self.root / "metal-a/ssh.log").read_text(), "inventory\nsession\n"
        )
        self.assertEqual(
            (self.root / "metal-b/ssh.log").read_text(),
            "inventory\ninventory\nsession\n",
        )

    def test_inventory_command_and_json_failures_stop_without_retry(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        for calls, failure in enumerate(("command", "malformed"), start=1):
            with self.subTest(failure=failure):
                result = self.controller(INVENTORY_FAILURE=failure)
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertTrue(config.exists())
                for host in ("metal-a", "metal-b"):
                    self.assertEqual(
                        (self.root / host / "ssh.log").read_text(),
                        "inventory\n" * calls,
                    )

    def test_lock_readiness_recovers_after_lost_reply_and_slow_diagnostics(self):
        files = [
            self.resource("var/lib/vm0-runner/stripe/pr-42/config", host=host)
            for host in ("metal-a", "metal-b")
        ]
        result = self.guarded_controller(READY_FAILURE="reset-once")
        progress = self.controller_progress()
        self.assertEqual(result.returncode, 0, progress)
        self.assertTrue((self.root / "delay-complete").exists(), progress)
        self.assertTrue(all(not file.exists() for file in files), progress)
        self.assertTrue('"cleaned": 1' in result.stdout, progress)
        self.assertEqual(
            (self.root / "metal-a/ssh.log").read_text(), "inventory\nsession\n"
        )
        self.assertEqual(
            (self.root / "metal-b/ssh.log").read_text(), "inventory\nsession\nsession\n"
        )

    def test_lock_readiness_failure_preserves_all_host_resources(self):
        files = [
            self.resource("var/lib/vm0-runner/stripe/pr-42/config", host=host)
            for host in ("metal-a", "metal-b")
        ]
        for failure, sessions in (("reset-always", 2), ("command", 1), ("invalid", 1)):
            with self.subTest(failure=failure):
                history = self.root / "metal-b/ssh.log"
                history.unlink(missing_ok=True)
                result = self.readiness_controller(
                    READY_FAILURE=failure,
                    expected_resets=sessions if failure == "reset-always" else 0,
                )
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertTrue(all(file.is_file() for file in files))
                self.assertEqual(
                    history.read_text(), "inventory\n" + "session\n" * sessions
                )

    def pre_dispatch_loss(self, failure, **env):
        files = [
            self.resource("var/lib/vm0-runner/stripe/pr-42/config", host=host)
            for host in ("metal-a", "metal-b")
        ]

        def open_event(path, flags):
            return os.open(path, flags | os.O_RDWR | os.O_NONBLOCK)

        with contextlib.ExitStack() as events:
            for name in ("disconnect-a", "diagnosing-a"):
                event = self.root / name
                os.mkfifo(event)
                events.enter_context(open(event, "rb", opener=open_event))
            return files, self.guarded_controller(READY_FAILURE=failure, **env)

    def test_reacquires_locks_when_old_release_receipt_is_lost(self):
        files, result = self.pre_dispatch_loss("prior-lost", DROP_RESTART_RELEASE="1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(all(not file.exists() for file in files), result.stdout)
        self.assertTrue((self.root / "released-b").is_file(), result.stderr)
        self.assertIn("Metal lock release before restart unconfirmed", result.stderr)
        self.assertIn('"cleaned": 1', result.stdout)
        self.assertEqual(
            (self.root / "metal-a/ssh.log").read_text(), "inventory\nsession\nsession\n"
        )
        self.assertEqual(
            (self.root / "metal-b/ssh.log").read_text(),
            "inventory\nsession\nsession\nsession\n",
        )

    def test_rechecks_github_authority_after_pre_dispatch_restart(self):
        owner = self.owner()
        self.github(
            runs=[owner],
            reopen_after_recovery=44,
            hide_owners_after_recovery=True,
            run_details={str(owner["id"]): owner},
        )
        selected = self.resource("var/lib/vm0-runner/stripe/pr-43/config")
        reopened = self.resource(
            "var/lib/vm0-runner/stripe/pr-44/config", host="metal-b"
        )
        owned, result = self.pre_dispatch_loss("prior-lost")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(all(file.is_file() for file in owned), result.stdout)
        self.assertTrue(reopened.is_file(), result.stdout)
        self.assertFalse(selected.exists(), result.stdout)
        self.assertIn('"deferred_owner": 1', result.stdout)
        self.assertIn('"skipped_open": 1', result.stdout)

    def test_pre_dispatch_command_failure_keeps_all_host_resources(self):
        files, result = self.pre_dispatch_loss("prior-lost-command")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(all(file.is_file() for file in files), result.stdout)
        self.assertIn(
            "namespace lock worker unavailable on metal-a.vm3.ai", result.stdout
        )
        self.assertEqual(
            (self.root / "metal-b/ssh.log").read_text(), "inventory\nsession\nsession\n"
        )

    def test_pre_dispatch_restart_does_not_retry_a_second_disconnect(self):
        files, result = self.pre_dispatch_loss("prior-lost-repeat")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertTrue(all(file.is_file() for file in files), result.stdout)
        self.assertEqual(
            (self.root / "metal-a/ssh.log").read_text(), "inventory\nsession\nsession\n"
        )

    def test_namespace_selection_is_explicit_and_fails_closed(self):
        selected = [
            self.resource(path)
            for path in (
                "var/lib/vm0-runner/runners/pr-42-api/config",
                "var/lib/vm0-runner/stripe/pr-42/config",
                "etc/systemd/system/vm0-stripe-listener-pr-42.service",
                "run/systemd/transient/vm0-runner-pr-42-native.service",
                "etc/systemd/system/vm0-runner-pr-42.service",
                "var/lib/vm0-runner/bin/pr-42-build/runner",
                "var/lib/vm0-runner/groups/vm0/smoke-pr-42-api/config",
                "etc/systemd/system/vm0-runner-pr-42-api.service.d/50-vm0-drain.conf",
            )
        ]
        other = self.resource("var/lib/vm0-runner/runners/pr-420-api/config")
        result = self.controller(RUNNER_PR_NUMBERS=" ")
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertTrue(all(path.is_file() for path in selected))
        self.assertEqual(other.read_text(), "fixture")
        result = self.controller(RUNNER_PR_NUMBERS=" 42, 9999 ")
        self.assertEqual(result.returncode, 0, result.stderr)
        for path in selected:
            self.assertFalse(path.exists(), path)
        self.assertEqual(other.read_text(), "fixture")
        log = (self.root / "metal-a/systemctl.log").read_text()
        self.assertEqual(log.count('"daemon-reload"'), 1)
        # A close event must fence a first claim even with no resources yet.
        for host in ("metal-a", "metal-b"):
            cutoff = self.root / host / "var/lock/vm0-runner-lifecycle-pr-9999.lock"
            self.assertTrue(cutoff.is_file(), result.stdout)
            self.assertEqual(cutoff.read_text(), "2026-10-02T00:00:00Z\n")

    def test_release_failure_does_not_claim_workflow_success(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        result = self.controller(RELEASE_ERROR="1")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertFalse(config.exists())
        self.assertIn('"unverified": 1', result.stdout)
        self.assertIn('"resource_result":{"hosts":', result.stdout)

    def test_partial_release_reply_obeys_deadline_and_preserves_resource_receipt(self):
        config = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        ready = self.root / "reply-ready"
        os.mkfifo(ready)
        descriptor = os.open(ready, os.O_RDWR | os.O_NONBLOCK)
        self.addCleanup(os.close, descriptor)
        with (
            (self.root / "partial-reply.log").open("w") as log,
            subprocess.Popen(
                [sys.executable, "-SB", str(TOOLS / "cleanup-metal-runners.py")],
                env={**self.env, "PARTIAL_RELEASE": "1", "METAL_HOSTS": "metal-a"},
                stdout=log,
                stderr=log,
            ) as process,
        ):
            try:
                self.assertTrue(
                    select.select([descriptor], [], [], 10)[0],
                    (self.root / "partial-reply.log").read_text(),
                )
                proxy = int(os.read(descriptor, 100).decode().strip())
                self.assertEqual(process.wait(timeout=10), 1)
                self.assertFalse(config.exists())
                self.assertFalse(Path(f"/proc/{proxy}").exists())
                subprocess.run(
                    [
                        "flock",
                        "--exclusive",
                        "--timeout",
                        "1",
                        str(
                            self.root
                            / "metal-a/var/lock/vm0-runner-lifecycle-pr-42.lock"
                        ),
                        "true",
                    ],
                    check=True,
                )
                output = (self.root / "partial-reply.log").read_text()
                records = [
                    json.loads(line)
                    for line in output.splitlines()
                    if line.startswith("{")
                ]
                result = next(record for record in records if record.get("pr") == 42)
                self.assertEqual(result["outcome"], "unverified")
                self.assertIn(
                    "worker response deadline exceeded", result["lifecycle_error"]
                )
                self.assertEqual(
                    result["resource_result"]["hosts"]["metal-a"]["outcome"], "cleaned"
                )
            finally:
                if process.poll() is None:
                    process.terminate()
                    process.wait(timeout=10)

    def test_interrupt_retires_nested_holders_and_remote_commands(self):
        unit = self.resource("etc/systemd/system/vm0-runner-pr-42-api.service")
        for number in range(41, 49):
            self.resource(f"etc/systemd/system/vm0-runner-pr-{number}-api.service")
        ready = self.root / "ready"
        os.mkfifo(ready)
        descriptor = os.open(ready, os.O_RDWR | os.O_NONBLOCK)
        self.addCleanup(os.close, descriptor)
        with (
            (self.root / "cancel.log").open("w") as log,
            subprocess.Popen(
                [sys.executable, "-SB", str(TOOLS / "cleanup-metal-runners.py")],
                env={**self.env, "BLOCK_STOP": "1"},
                stdout=log,
                stderr=log,
            ) as process,
        ):
            try:
                readable, _, _ = select.select([descriptor], [], [], 10)
                self.assertTrue(readable, (self.root / "cancel.log").read_text())
                child = int(os.read(descriptor, 100).decode().strip())
                process.send_signal(signal.SIGINT)
                self.assertEqual(process.wait(timeout=10), 128 + signal.SIGINT)
                self.assertTrue(unit.exists())
                for host in ("metal-a", "metal-b"):
                    for number in range(41, 49):
                        subprocess.run(
                            [
                                "flock",
                                "--exclusive",
                                "--timeout",
                                "1",
                                str(
                                    self.root
                                    / host
                                    / "var/lock"
                                    / f"vm0-runner-lifecycle-pr-{number}.lock"
                                ),
                                "true",
                            ],
                            check=True,
                        )
                state = Path(f"/proc/{child}/stat")
                self.assertTrue(
                    not state.exists() or state.read_text().split()[2] == "Z"
                )
            finally:
                if process.poll() is None:
                    process.terminate()
                    process.wait(timeout=10)

    def test_worker_deadline_stops_the_batch_and_reaps_systemctl(self):
        first = self.resource("etc/systemd/system/vm0-runner-pr-41-api.service")
        second = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        os.mkfifo(self.root / "ready")
        descriptor = os.open(self.root / "ready", os.O_RDWR | os.O_NONBLOCK)
        self.addCleanup(os.close, descriptor)
        with subprocess.Popen(
            [
                sys.executable,
                "-SB",
                str(TOOLS / "cleanup-metal-resources.py"),
                "session",
                "41",
                "42",
                "--root",
                str(self.root / "metal-a"),
            ],
            env={
                **self.env,
                "BLOCK_STOP": "1",
                "FIXTURE_HOST": str(self.root / "metal-a"),
            },
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ) as process:
            try:
                self.assertTrue(select.select([process.stdout], [], [], 15)[0])
                self.assertEqual(
                    json.loads(process.stdout.readline()), {"ready": [41, 42]}
                )
                process.stdin.write(
                    json.dumps(
                        {
                            "operation": "cleanup",
                            "closedAt": dict.fromkeys([41, 42], "2026-10-02T00:00:00Z"),
                        }
                    )
                    + "\n"
                )
                process.stdin.flush()
                readable, _, _ = select.select([descriptor], [], [], 15)
                self.assertTrue(readable)
                child = int(os.read(descriptor, 100).decode().strip())
                process.send_signal(signal.SIGALRM)
                self.assertEqual(process.wait(timeout=15), 124, process.stderr.read())
                self.assertTrue(first.exists())
                self.assertTrue(second.exists())
                self.assertFalse(Path(f"/proc/{child}").exists())
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)

    def test_worker_eof_stops_mutation_before_releasing_its_own_locks(self):
        first = self.resource("etc/systemd/system/vm0-runner-pr-41-api.service")
        second = self.resource("var/lib/vm0-runner/stripe/pr-42/config")
        os.mkfifo(self.root / "ready")
        descriptor = os.open(self.root / "ready", os.O_RDWR | os.O_NONBLOCK)
        self.addCleanup(os.close, descriptor)
        with subprocess.Popen(
            [
                sys.executable,
                "-SB",
                str(TOOLS / "cleanup-metal-resources.py"),
                "session",
                "41",
                "42",
                "--root",
                str(self.root / "metal-a"),
            ],
            env={
                **self.env,
                "BLOCK_STOP": "1",
                "FIXTURE_HOST": str(self.root / "metal-a"),
            },
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ) as process:
            try:
                self.assertTrue(select.select([process.stdout], [], [], 15)[0])
                self.assertEqual(
                    json.loads(process.stdout.readline()), {"ready": [41, 42]}
                )
                process.stdin.write(
                    json.dumps(
                        {
                            "operation": "cleanup",
                            "closedAt": dict.fromkeys([41, 42], "2026-10-02T00:00:00Z"),
                        }
                    )
                    + "\n"
                )
                process.stdin.flush()
                self.assertTrue(select.select([descriptor], [], [], 15)[0])
                child = int(os.read(descriptor, 100).decode().strip())
                process.stdin.close()
                self.assertEqual(process.wait(timeout=15), 143)
                self.assertTrue(first.exists())
                self.assertTrue(second.exists())
                self.assertFalse(Path(f"/proc/{child}").exists())
                for number in (41, 42):
                    subprocess.run(
                        [
                            "flock",
                            "--exclusive",
                            "--timeout",
                            "1",
                            str(
                                self.root
                                / "metal-a/var/lock"
                                / f"vm0-runner-lifecycle-pr-{number}.lock"
                            ),
                            "true",
                        ],
                        check=True,
                    )
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)

    def test_command_replays_deferred_signal_and_reaps_child(self):
        resources = runpy.run_path(str(TOOLS / "cleanup-metal-resources.py"))
        command_fn = resources["command"]
        real_popen = subprocess.Popen
        sleep_cmd = shutil.which("sleep") or "sleep"

        def on_alrm(_signum, _frame):
            raise SystemExit(124)

        def on_term(_signum, _frame):
            raise SystemExit(143)

        prev_alrm = signal.signal(signal.SIGALRM, on_alrm)
        prev_term = signal.signal(signal.SIGTERM, on_term)
        self.addCleanup(signal.signal, signal.SIGALRM, prev_alrm)
        self.addCleanup(signal.signal, signal.SIGTERM, prev_term)

        def reap_if_alive(proc):
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=5)

        # 1. SIGALRM arrives inside Popen() after fork/exec: child is reaped and 124 raised.
        spawned = []

        def popen_with_alarm(*args, **kwargs):
            proc = real_popen(*args, **kwargs)
            self.addCleanup(reap_if_alive, proc)
            spawned.append(proc)
            os.kill(os.getpid(), signal.SIGALRM)
            return proc

        with (
            patch.object(
                resources["subprocess"], "Popen", side_effect=popen_with_alarm
            ),
            self.assertRaises(SystemExit) as caught,
        ):
            command_fn(sleep_cmd, "300")
        self.assertEqual(caught.exception.code, 124)
        self.assertEqual(len(spawned), 1)
        self.assertFalse(Path(f"/proc/{spawned[0].pid}").exists())
        self.assertIs(signal.getsignal(signal.SIGALRM), on_alrm)
        self.assertIs(signal.getsignal(signal.SIGTERM), on_term)

        # 2. SIGALRM arrives while Popen() fails with OSError: deadline is not swallowed.
        def failing_popen(*_args, **_kwargs):
            os.kill(os.getpid(), signal.SIGALRM)
            raise FileNotFoundError("missing binary")

        with (
            patch.object(resources["subprocess"], "Popen", side_effect=failing_popen),
            self.assertRaises(SystemExit) as caught,
        ):
            command_fn("missing-binary")
        self.assertEqual(caught.exception.code, 124)
        self.assertIs(signal.getsignal(signal.SIGALRM), on_alrm)

        # 3. SIGTERM arrives during wait() after SIGALRM: wait() completes and reaps child.
        spawned.clear()

        def popen_with_term_in_wait(*args, **kwargs):
            proc = real_popen(*args, **kwargs)
            self.addCleanup(reap_if_alive, proc)
            spawned.append(proc)
            real_wait = proc.wait
            sent = []

            def wait_with_term(*w_args, **w_kwargs):
                if not sent:
                    sent.append(True)
                    os.kill(os.getpid(), signal.SIGTERM)
                return real_wait(*w_args, **w_kwargs)

            proc.wait = wait_with_term
            os.kill(os.getpid(), signal.SIGALRM)
            return proc

        with (
            patch.object(
                resources["subprocess"], "Popen", side_effect=popen_with_term_in_wait
            ),
            self.assertRaises(SystemExit) as caught,
        ):
            command_fn(sleep_cmd, "300")
        self.assertEqual(caught.exception.code, 124)
        self.assertEqual(len(spawned), 1)
        self.assertFalse(Path(f"/proc/{spawned[0].pid}").exists())
        self.assertIs(signal.getsignal(signal.SIGALRM), on_alrm)
        self.assertIs(signal.getsignal(signal.SIGTERM), on_term)

        # 4. SIGALRM arrives during kill/wait after TimeoutExpired: deadline is replayed.
        spawned.clear()

        def popen_with_timeout_then_alarm(*args, **kwargs):
            proc = real_popen(*args, **kwargs)
            self.addCleanup(reap_if_alive, proc)
            spawned.append(proc)
            real_wait = proc.wait
            sent = []

            def failing_communicate(*_c_args, **_c_kwargs):
                raise subprocess.TimeoutExpired(args[0], 35)

            def wait_with_alarm(*w_args, **w_kwargs):
                if not sent:
                    sent.append(True)
                    os.kill(os.getpid(), signal.SIGALRM)
                return real_wait(*w_args, **w_kwargs)

            proc.communicate = failing_communicate
            proc.wait = wait_with_alarm
            return proc

        with (
            patch.object(
                resources["subprocess"],
                "Popen",
                side_effect=popen_with_timeout_then_alarm,
            ),
            self.assertRaises(SystemExit) as caught,
        ):
            command_fn(sleep_cmd, "300")
        self.assertEqual(caught.exception.code, 124)
        self.assertEqual(len(spawned), 1)
        self.assertFalse(Path(f"/proc/{spawned[0].pid}").exists())
        self.assertIs(signal.getsignal(signal.SIGALRM), on_alrm)
        self.assertIs(signal.getsignal(signal.SIGTERM), on_term)

    def stripe_fixture(self):
        (self.root / "stripe-bin").mkdir()
        for name, contents in (
            ("bin/ssh", PYTHON_SHEBANG + STRIPE_SSH),
            ("stripe-bin/systemd-run", STRIPE_SYSTEMD_RUN),
            ("stripe-bin/bash", STRIPE_INSTALL),
        ):
            path = self.root / name
            path.write_text(contents)
            path.chmod(0o755)
        self.github(run_details={"123": {"created_at": "2026-10-01T01:00:00Z"}})
        self.stripe_host = self.root / "metal-b"
        self.addCleanup(self.retire_stripe_workers)
        self.stripe_state = self.stripe_host / "run/vm0-ci-stripe-deployments/pr-42"
        self.stripe_unit = self.resource(
            "etc/systemd/system/vm0-stripe-listener-pr-42.service", host="metal-b"
        )
        self.state(
            self.stripe_unit.name, host="metal-b", ActiveState="inactive", Job="91"
        )
        self.stripe_lock = self.resource(
            "var/lock/vm0-runner-lifecycle-pr-42.lock", host="metal-b", contents=""
        )
        self.stripe_env = {
            **self.env,
            "FIXTURE_PYTHON": sys.executable,
            "JOB_REF": "pr-42",
            "METAL_HOSTS": "metal-b",
            "GITHUB_RUN_ATTEMPT": "1",
            "API_PREVIEW_URL": "https://preview.example.test",
            "STRIPE_SECRET_KEY": "sk_test_stripefixture",
            "VERCEL_AUTOMATION_BYPASS_SECRET": "fixture/bypass+",
        }

    def retire_stripe_workers(self):
        pids_file = self.stripe_host / "stripe-worker.pids"
        if not pids_file.exists():
            return
        marker = str(self.root).encode()
        for line in pids_file.read_text().splitlines():
            if not line.isdigit():
                continue
            pid = int(line)
            try:
                cmdline = Path(f"/proc/{pid}/cmdline").read_bytes()
            except OSError:
                continue
            if marker not in cmdline:
                continue
            with contextlib.suppress(ProcessLookupError):
                os.killpg(pid, signal.SIGKILL)

    @contextlib.contextmanager
    def stripe_controller(self, **options):
        with subprocess.Popen(
            ["bash", str(TOOLS / "start-stripe-listener.sh")],
            env={**self.stripe_env, **options},
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ) as process:
            try:
                yield process
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)

    def wait_for_stripe_worker(self, process):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            record_file = self.stripe_state / "current.json"
            if record_file.is_file():
                record = json.loads(record_file.read_text())
                stage = self.stripe_state / record["operation"]
                if stage.is_dir() and not (stage / "settings.json").exists():
                    return
            if process.poll() is not None:
                self.fail(str(process.communicate()))
            time.sleep(0.02)
        self.fail("worker did not consume its inputs before waiting for the lock")

    def stripe_unit_mutations(self):
        lines = (self.stripe_host / "systemctl.log").read_text().splitlines()
        return [
            args[0] for args in map(json.loads, lines) if self.stripe_unit.name in args
        ]

    def stripe_progress(self):
        # Report only fixture milestones, never command arguments or worker output.
        host = self.stripe_host
        ssh = host / "stripe-ssh.log"
        calls = ssh.read_text().splitlines() if ssh.exists() else []
        commands = (
            self.stripe_unit_mutations() if (host / "systemctl.log").exists() else []
        )
        operations = ("show", "stop", "disable", "reset-failed", "start", "is-active")
        last = next((op for op in reversed(commands) if op in operations), "none")
        return (
            f"submits={calls.count('submit')}, observations={calls.count('observe')}, "
            f"worker_log_created={(host / 'stripe-worker.log').exists()}, "
            f"systemctl_calls={len(commands)}, last_listener_command={last}"
        )

    def test_stripe_preview_rejects_live_credentials_before_contacting_host(self):
        self.stripe_fixture()
        for key_type in ("sk", "rk"):
            with self.subTest(key_type=key_type):
                live_key = f"{key_type}_live_fixture"
                with self.stripe_controller(STRIPE_SECRET_KEY=live_key) as process:
                    output, errors = process.communicate(timeout=15)
                    self.assertNotEqual(process.returncode, 0)
                self.assertIn("test-mode Stripe API key required", errors)
                self.assertNotIn(live_key, output + errors)
                self.assertFalse((self.stripe_host / "stripe-ssh.log").exists())

    def test_stripe_preview_subscribes_to_the_task_invoice_lifecycle(self):
        self.stripe_fixture()
        with self.stripe_controller(STRIPE_SECRET_KEY="rk_test_fixture") as process:
            output, errors = process.communicate(timeout=20)
            self.assertEqual(process.returncode, 0, output + errors)
        command = next(
            line for line in self.stripe_unit.read_text().splitlines()
            if line.startswith("ExecStart=")
        ).split()
        self.assertEqual(
            set(command[command.index("--events") + 1].split(",")),
            {
                "checkout.session.completed", "customer.subscription.updated",
                "customer.subscription.deleted", "invoice.created", "invoice.updated",
                "invoice.finalized", "invoice.deleted", "invoice.voided",
                "invoice.marked_uncollectible", "invoice.paid",
            },
        )

    def test_stripe_recovers_original_listener_after_both_reply_losses(self):
        self.stripe_fixture()
        with self.stripe_lock.open("r+") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            with self.stripe_controller(DROP_STRIPE_REPLIES="1") as process:
                self.wait_for_stripe_worker(process)
                self.assertEqual(self.stripe_unit.read_text(), "fixture")
                self.assertFalse((self.stripe_host / "systemctl.log").exists())
                fcntl.flock(lock, fcntl.LOCK_UN)
                try:
                    output, errors = process.communicate(timeout=20)
                except subprocess.TimeoutExpired:
                    self.fail(
                        f"Stripe controller timed out recovering listener: "
                        f"{self.stripe_progress()}"
                    )
                self.assertEqual(process.returncode, 0, output + errors)
        self.assertIn("submission response unavailable", output)
        self.assertIn("observation unavailable", output)
        self.assertIn("listener is ready on metal-b", output)
        self.assertEqual(
            (self.stripe_host / "stripe-ssh.log")
            .read_text()
            .splitlines()
            .count("submit"),
            1,
        )
        mutations = self.stripe_unit_mutations()
        self.assertLess(mutations.index("stop"), mutations.index("start"))
        self.assertEqual(mutations.count("start"), 1)
        self.assertEqual(
            list(self.stripe_state.iterdir()), [self.stripe_state / "current.json"]
        )
        directory = self.stripe_host / "var/lib/vm0-runner/stripe/pr-42"
        self.assertIn("fixture%2Fbypass%2B", (directory / "env").read_text())
        self.assertNotIn(
            "fixture/bypass+", self.stripe_unit.read_text() + output + errors
        )
        self.assertNotIn("sk_test_stripefixture", output + errors)

        # A legacy replacement can retire the installed listener even while
        # the old operation result remains on host tmpfs.
        (directory / ".deployment").unlink()
        with self.stripe_controller() as process:
            output, errors = process.communicate(timeout=10)
            self.assertNotEqual(process.returncode, 0, output + errors)
            self.assertIn("receipt no longer matches", errors)
        self.assertEqual(self.stripe_unit_mutations().count("start"), 1)

    def test_stripe_stop_failure_preserves_the_original_listener_files(self):
        self.stripe_fixture()
        with self.stripe_controller(MUTATION_ERROR="1") as process:
            output, errors = process.communicate(timeout=10)
            self.assertNotEqual(process.returncode, 0, output + errors)
        self.assertIn("failed to retire original listener", errors)
        self.assertEqual(self.stripe_unit.read_text(), "fixture")
        self.assertNotIn("start", self.stripe_unit_mutations())

    def test_stripe_refuses_to_start_if_manager_still_needs_reload(self):
        self.stripe_fixture()
        with self.stripe_controller(STALE_STRIPE_UNIT="1") as process:
            output, errors = process.communicate(timeout=10)
            self.assertNotEqual(process.returncode, 0, output + errors)
        self.assertNotIn("start", self.stripe_unit_mutations())

    def test_stripe_startup_and_cleanup_share_the_reload(self):
        self.stripe_fixture()
        removed = self.resource(
            "etc/systemd/system/vm0-stripe-listener-pr-43.service", host="metal-b"
        )
        host = self.stripe_host

        # Release cleanup before joining its thread, including on controller failure.
        with (
            ThreadPoolExecutor(max_workers=1) as pool,
            (host / "cleanup-reload.lock").open("w") as gate,
        ):
            fcntl.flock(gate, fcntl.LOCK_EX)
            gate_deadline = time.monotonic() + 10
            # Match the cleanup session wait to the two bounded phases this test holds the gate.
            cleanup = pool.submit(
                self.worker,
                "cleanup",
                43,
                host="metal-b",
                reply_timeout=25,
                CLEANUP_RELOAD_GATE=gate.name,
            )
            while not (host / "cleanup-wrote-unit-files").exists():
                if cleanup.done():
                    result, payload = cleanup.result()
                    self.fail(
                        f"cleanup finished before the reload gate "
                        f"(exit {result.returncode}): {result.stderr} {payload}"
                    )
                if time.monotonic() >= gate_deadline:
                    self.fail(
                        f"cleanup did not reach the reload gate: "
                        f"{self.cleanup_progress(host)}"
                    )
                time.sleep(0.02)
            self.assertFalse(removed.exists())
            with self.stripe_controller() as process:
                publish_deadline = time.monotonic() + 10
                deployment = host / "var/lib/vm0-runner/stripe/pr-42/.deployment"
                while process.poll() is None and not deployment.is_file():
                    if time.monotonic() >= publish_deadline:
                        self.fail(
                            f"Stripe deployment not published before the reload "
                            f"deadline: {self.stripe_progress()}"
                        )
                    time.sleep(0.02)
                if not deployment.is_file():
                    self.fail(
                        f"Stripe controller exited with {process.returncode} before "
                        f"publication: {self.stripe_progress()}"
                    )

                # Publication follows reload and listener readiness. Cleanup can
                # resume while the controller polls for the matching receipt.
                gate.close()
                try:
                    process.communicate(timeout=10)
                except subprocess.TimeoutExpired:
                    self.fail(
                        f"Stripe controller timed out confirming published "
                        f"deployment: {self.stripe_progress()}"
                    )
                if process.returncode:
                    self.fail(
                        f"Stripe controller exited with {process.returncode} after "
                        f"publication: {self.stripe_progress()}"
                    )

        result, payload = cleanup.result()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["43"]["outcome"], "cleaned", payload["43"])
        self.assertEqual(
            (host / "systemctl.log").read_text().count('"daemon-reload"'), 1
        )
        self.assertEqual(self.stripe_unit_mutations().count("start"), 1)

    def test_stripe_queued_worker_checks_closure_and_cleanup_retires_receipt(self):
        self.stripe_fixture()
        with self.stripe_lock.open("r+") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            with self.stripe_controller() as process:
                self.wait_for_stripe_worker(process)
                os.pwrite(lock.fileno(), b"2026-10-02T00:00:00Z\n", 0)
                fcntl.flock(lock, fcntl.LOCK_UN)
                output, errors = process.communicate(timeout=10)
                self.assertNotEqual(process.returncode, 0, output + errors)
                self.assertIn("failed to check admission", errors)
        self.assertEqual(self.stripe_unit.read_text(), "fixture")
        self.assertFalse((self.stripe_host / "systemctl.log").exists())
        result, payload = self.worker("cleanup", 42, host="metal-b")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(payload["42"]["outcome"], "cleaned")
        self.assertFalse(self.stripe_state.exists())
        with self.stripe_controller() as process:
            _, errors = process.communicate(timeout=10)
            self.assertNotEqual(process.returncode, 0, errors)
            self.assertIn("predates PR closure", errors)

    def test_closed_pr_cleanup_preserves_a_newer_staged_stripe_operation(self):
        path = self.resource(
            "run/vm0-ci-stripe-deployments/pr-42/current.json",
            contents=json.dumps(
                {
                    "operation": "a" * 64,
                    "generation": ["2026-10-03T00:00:00Z", 123, 1],
                    "status": "pending",
                }
            ),
        )
        path.parent.parent.chmod(0o700)
        _, payload = self.worker("cleanup", 42)
        self.assertEqual(payload["42"]["outcome"], "failed")
        self.assertEqual(payload["42"]["error"], "resources remain after cleanup")
        self.assertTrue(path.is_file())


SLOW_TESTS_FIRST = (
    "test_lock_readiness_recovers_after_lost_reply_and_slow_diagnostics",
    "test_partial_release_reply_obeys_deadline_and_preserves_resource_receipt",
    "test_pre_dispatch_restart_does_not_retry_a_second_disconnect",
    "test_reacquires_locks_when_old_release_receipt_is_lost",
    "test_rechecks_github_authority_after_pre_dispatch_restart",
    "test_scheduled_sweep_rechecks_owners_seen_before_their_batch",
    "test_pre_dispatch_command_failure_keeps_all_host_resources",
    "test_disappeared_run_is_rechecked_before_cleanup",
    "test_stripe_recovers_original_listener_after_both_reply_losses",
    "test_cleanup_retains_files_until_cgroup_execution_drains",
    "test_lock_readiness_failure_preserves_all_host_resources",
    "test_stripe_queued_worker_checks_closure_and_cleanup_retires_receipt",
    "test_stripe_startup_and_cleanup_share_the_reload",
)


def _resolve_internal_jobs() -> int:
    raw = os.environ.get("WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS", "").strip()
    if raw.isdigit() and int(raw) > 0:
        requested = int(raw)
        # Two cases block on 5-6s waits at 0% CPU; 3 workers overlap those waits
        # with active cases without oversubscribing sibling shard tests.
        return 1 if requested == 1 else max(3, requested)
    return max(1, min(4, os.cpu_count() or 1))


def _run_single_test(test_name: str) -> tuple[str, bool, str]:
    suite = unittest.TestSuite([CleanupTests(test_name)])
    stream = io.StringIO()
    result = unittest.TextTestRunner(stream=stream, verbosity=1).run(suite)
    return test_name, result.wasSuccessful(), stream.getvalue()


def _run_parallel() -> int:
    names = list(unittest.defaultTestLoader.getTestCaseNames(CleanupTests))
    assert set(SLOW_TESTS_FIRST) <= set(names)
    priority = {name: index for index, name in enumerate(SLOW_TESTS_FIRST)}
    names.sort(key=lambda name: (priority.get(name, len(priority)), name))
    workers = min(_resolve_internal_jobs(), len(names))
    if workers <= 1:
        unittest.main()
        return 0

    started = time.monotonic()
    failures: list[tuple[str, str]] = []
    ctx = (
        multiprocessing.get_context("fork")
        if "fork" in multiprocessing.get_all_start_methods()
        else None
    )
    with ProcessPoolExecutor(max_workers=workers, mp_context=ctx) as pool:
        futures = [pool.submit(_run_single_test, name) for name in names]
        for future in as_completed(futures):
            test_name, ok, output = future.result()
            if not ok:
                failures.append((test_name, output))

    elapsed = time.monotonic() - started
    if failures:
        for test_name, output in sorted(failures):
            sys.stderr.write(f"=== FAIL: {test_name} ===\n{output}\n")
        sys.stderr.write(
            f"Ran {len(names)} tests in {elapsed:.3f}s\n\nFAILED ({len(failures)} failed)\n"
        )
        return 1
    sys.stderr.write(f"Ran {len(names)} tests in {elapsed:.3f}s\n\nOK\n")
    return 0


if __name__ == "__main__":
    if len(sys.argv) > 1:
        unittest.main()
    else:
        sys.exit(_run_parallel())
