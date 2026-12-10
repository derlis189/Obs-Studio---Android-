#!/usr/bin/env python3
"""Exercise private plugin/SAF transactions and verify Program pixels in Android PiP."""
import argparse
import io
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
from PIL import Image

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--adb', required=True)
parser.add_argument('--serial', required=True)
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
package = 'org.obsandroid.port.egmtest'
run_id = uuid.uuid4().hex

def adb(*command):
    return subprocess.check_output([args.adb, '-s', args.serial, *command], stderr=subprocess.DEVNULL)

try:
    adb('shell', 'am', 'start', '-S', '-W', '-n', package + '/org.obsandroid.port.PipProbeActivity', '--es', 'run_id', run_id)
    deadline = time.monotonic() + 35
    report = None
    while time.monotonic() < deadline:
        try:
            candidate = json.loads(adb('shell', 'run-as', package, 'cat', 'files/p2-storage-pip.json'))
            if candidate.get('run_id') == run_id:
                report = candidate
                break
        except (subprocess.CalledProcessError, ValueError):
            pass
        time.sleep(.3)
    if not report or not report.get('pass'):
        raise SystemExit(f'Storage test failed: {report}')
    bounds = None
    for _ in range(30):
        state = adb('shell', 'dumpsys', 'activity', 'activities').decode('utf-8', errors='replace')
        if 'mode=pinned' in state:
            match = re.search(r'ActivityRecord[^\n]*org\.obsandroid\.port\.PictureInPictureActivity.*?mBounds=Rect\((\d+), (\d+) - (\d+), (\d+)\)', state, re.S)
            if match:
                bounds = tuple(map(int, match.groups()))
                break
        time.sleep(.2)
    if not bounds:
        raise SystemExit('Program monitor did not enter PiP')
    # Inspect only the known test window; do not save the rest of the phone screen.
    screen = Image.open(io.BytesIO(adb('exec-out', 'screencap', '-p'))).convert('RGB')
    left, top, right, bottom = bounds
    points = [(left + (right-left)*n//4, top + (bottom-top)//2) for n in (1, 2, 3)]
    pixels = [list(screen.getpixel(point)) for point in points]
    verified = all(abs(actual-expected) <= 5 for pixel in pixels for actual, expected in zip(pixel, [32, 64, 128]))
    report.update(pip_mode='pinned', pip_bounds=bounds, pip_program_pixels=pixels, pip_color_verified=verified)
    if not verified:
        raise SystemExit(f'Wrong Program pixels in PiP: {pixels}')
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print('STORAGE_PIP_PASS verified plugin revisions, rollback, native seekable SAF, pipe fallback and real PiP Program pixels')
finally:
    adb('shell', 'am', 'force-stop', package)
