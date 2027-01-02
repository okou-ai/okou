import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time

capture = runpy.run_path("android/scripts/capture.py")
out = capture["OUTPUT"]
raw = capture["RAW"]
raw.mkdir(parents=True, exist_ok=True)
package = 'ai.okou.android'
images = []
activity = ['am', 'start', '-W', '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER', '-n', package + '/.MainActivity']

def adb(*args, **opts):
    return subprocess.check_output(['adb', *args], timeout=45, **opts)

def shell(*args, **opts):
    return adb('shell', *args, **opts).decode().strip()

def image(name):
    path = raw / (name + ".png")
    path.write_bytes(adb('exec-out', 'screencap', '-p'))
    width, height = capture["png_size"](path)
    info = dict(runId=os.environ["OKOU_CAPTURE_RUN_ID"], width=width, height=height,
                api=35, abi="x86_64", sha256=hashlib.sha256(path.read_bytes()).hexdigest())
    capture["write_json"](path.with_suffix('.png.json'), info)
    images.append(path.name)

def logs_now():
    return adb("logcat", "-d", "-v", "raw", "SampleButton:I", "*:S").decode()

def button():
    logs = logs_now()
    matches = re.findall(r"pos (\d+) (\d+)", logs)
    return matches[-1] if matches else None

def set_next(mode):
    result = shell('am', 'start', '-W', '-n', package + '/.MainActivity', '--es', 'nextTrial', mode)
    if "Error:" in result:
        raise RuntimeError(result)
    time.sleep(0.25)

def trial(name, mode, action=True, screenshot=False, returning=None):
    if not returning:
        set_next(mode)
        shell("am", "force-stop", package)
    else:
        shell('input', 'keyevent', 'HOME')
        time.sleep(.55)
    adb('logcat', '-c')
    ms = 6500 if mode in ('slow','failure') else 5150
    remote = '/data/misc/perfetto-traces/' + name + '.pftrace'
    cfg = '''
buffers { size_kb: 65536 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "sched/sched_switch"
  ftrace_events: "sched/sched_waking"
  ftrace_events: "sched/sched_process_exit"
  ftrace_events: "task/task_newtask"
  ftrace_events: "task/task_rename"
  atrace_categories: "am"
  atrace_categories: "wm"
  atrace_categories: "view"
  atrace_categories: "gfx"
  atrace_categories: "input"
  atrace_categories: "dalvik"
  atrace_categories: "binder_driver"
  atrace_apps: "ai.okou.android"
} } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
duration_ms: ''' + str(ms) + '\n'
    shell("perfetto", "--background-wait", "--txt", "-c", "-", "-o", remote, input=cfg.encode())
    start = time.monotonic()
    options = ['-f','0x10008000'] if returning == 'warm' else []
    result = shell(*activity, *options)
    print(name, result.replace('\n',' '))
    def wait_for(label):
        while time.monotonic() - start < ms/1000 - .5:
            if label in logs_now():
                return True
            time.sleep(.05)
        return False
    focused = wait_for("window")
    print("window focus", focused)
    if mode == "signedout" and focused:
        shell('input','text','ca')
    if action and focused:
        xy = button()
        if returning == "hot" and not xy:
            xy = previous
        while not xy and time.monotonic() - start < ms/1000 - 1:
            time.sleep(.06)
            xy = button()
        print('button', xy)
        if xy:
            shell('input', 'tap', *xy)
            if wait_for("field"):
                shell('input', 'text', 'ca')
    time.sleep(max(0, start + ms/1000 + .24 - time.monotonic()))
    adb('pull',remote,str(out / (name+'.pftrace')))
    if screenshot:
        image(name)
    proc = subprocess.run(['adb','shell','pidof',package], capture_output=True, text=True)
    print(name,'pid',proc.stdout.strip())
    if proc.returncode:
        print(adb('logcat','-b','crash','-d').decode()[:2500])
        raise RuntimeError('process exited')

print(shell("wm","size"),shell("wm","density"))
print(shell("cmd","package","compile","-m","verify","-f",package))
print(shell(*activity))
time.sleep(3)
image("seed")
try:
    for idx,mode in enumerate(['both','ordered']):
        trial(f'prime-{mode}',mode, screenshot=idx == 0)
    for k,order in enumerate([['both','ordered'],['ordered','both']]*6):
        for mode in order:
            trial(f'{k}-{mode}',mode, screenshot=k == 0)
    for k in range(3):
        trial(f'base{k}', 'ordered', False, k == 0)
        previous = button()
        trial(f'hot{k}', 'ordered', returning='hot')
        trial(f'warm{k}', 'ordered', returning='warm', screenshot=k == 0)
    for mode in ('uncached', 'slow', 'signedout', 'failure'):
        trial(mode,mode,mode not in ('signedout','failure'),True)
finally:
    capture["collect"](images)
