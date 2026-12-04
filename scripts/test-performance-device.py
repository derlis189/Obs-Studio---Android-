# SPDX-License-Identifier: GPL-2.0-or-later
"""Debug APK only. Private fixtures, loopback RTMP and app-private MP4; no public stream keys."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='org.obsandroid.port')
    parser.add_argument('--mode', choices=['smoke', 'resize', 'adaptive', 'codecs', 'vtuber', 'vertical', 'real', 'camera', 'screen_camera', 'browser'], default='smoke')
    parser.add_argument('--seconds', type=int, default=20)
    parser.add_argument('--sdk-root', default=os.environ.get('ANDROID_SDK_ROOT', str(Path(os.environ['LOCALAPPDATA']) / 'Android/Sdk')))
    parser.add_argument('--interrupt-at', type=int, default=0, help='Close only the local test RTMP connections at this second')
    parser.add_argument('--usb-reconnect-at', type=int, default=0,
                        help='Force only the selected ADB transport to reconnect at this sample')
    parser.add_argument('--keep-studio', action='store_true', help='Use the open OBS session and keep its screen permission')
    parser.add_argument('--host-decode', action='store_true', help='Decode received files on the PC without pushing them back to the device')
    args = parser.parse_args()
    if args.package not in ('org.obsandroid.port', 'org.obsandroid.port.egmtest'):
        parser.error('--package must be an OBS production or isolated regression package')
    if not 12 <= args.seconds <= 3600:
        parser.error('--seconds must be between 12 and 3600')
    if args.mode == 'adaptive' and args.seconds < 30:
        parser.error('--mode adaptive requires at least 30 seconds')
    if args.usb_reconnect_at and not 3 <= args.usb_reconnect_at <= args.seconds - 30:
        parser.error('--usb-reconnect-at requires at least 30 seconds after the reset')
    if args.usb_reconnect_at and args.interrupt_at:
        parser.error('Select one controlled interruption per run')
    run = ROOT / 'out/performance-checks' / (args.mode + '-' + time.strftime('%Y%m%d-%H%M%S'))
    run.mkdir(parents=True)
    adb = Path(args.sdk_root) / 'platform-tools/adb.exe'
    base = [str(adb), '-s', args.serial]

    def command(*words, check=True):
        result = subprocess.run(base + list(words), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if check and result.returncode:
            raise RuntimeError('ADB operation failed: ' + result.stderr.decode(errors='replace'))
        return result

    def read_report(name):
        result = command('shell', 'run-as', args.package, 'cat', 'files/' + name, check=False)
        try:
            return json.loads(result.stdout) if result.returncode == 0 else None
        except (ValueError, UnicodeError):
            return None

    def restore_transport_if_needed(second):
        listed = command('reverse', '--list', check=False)
        if listed.returncode:
            return
        present = {line.split()[1] for line in listed.stdout.decode().splitlines() if len(line.split()) == 3}
        restored = []
        for port in ('tcp:1935', 'tcp:18081'):
            if port not in present and command('reverse', port, port, check=False).returncode == 0:
                restored.append(port)
        if restored:
            with (run / 'usb-tunnel-restorations.ndjson').open('a', encoding='utf-8') as trace:
                trace.write(json.dumps({'after_sample': second, 'restored': restored}) + '\n')
            print('LOCAL_USB_TUNNEL_RESTORED ' + str(second), flush=True)

    def retrieve_recording():
        recording = run / ('recording-' + args.mode + '.mp4')
        with recording.open('wb') as destination:
            result = subprocess.run(base + ['exec-out', 'run-as', args.package, 'cat',
                'files/performance-' + args.mode + '.mp4'], stdout=destination, stderr=subprocess.PIPE)
        if result.returncode or recording.stat().st_size == 0:
            recording.unlink(missing_ok=True)
            raise RuntimeError('Could not retrieve the recorded test file')
        return recording

    node = shutil.which('node')
    if not node:
        raise RuntimeError('Node.js is required for the loopback RTMP receiver')
    receiver_log = (run / 'receiver.log').open('wb')
    receiver_error = (run / 'receiver-errors.log').open('wb')
    receiver = subprocess.Popen([node, str(ROOT / 'scripts/rtmp-receiver/performance.cjs'), str(run / 'received')],
        cwd=ROOT, stdout=receiver_log, stderr=receiver_error,
        creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
    result_name = 'performance-' + args.mode + '.json'
    progress_name = 'performance-' + args.mode + '-progress.json'
    old = read_report(result_name) or {}
    old_id = old.get('run_id')
    interrupted = False
    usb_reset = None
    started = time.monotonic()
    report = None
    try:
        time.sleep(.5)
        if receiver.poll() is not None:
            raise RuntimeError('Loopback receiver could not start; check ports 1935 and 18081 and receiver-errors.log')
        fixture = ROOT / 'android/test-assets/performance-browser.html'
        command('push', str(fixture), '/data/local/tmp/performance-browser.html')
        command('shell', 'run-as', args.package, 'cp', '/data/local/tmp/performance-browser.html', 'files/performance-browser.html')
        command('reverse', 'tcp:1935', 'tcp:1935')
        command('reverse', 'tcp:18081', 'tcp:18081')
        if not args.keep_studio:
            command('shell', 'am', 'start', '-W', '-n', args.package + '/org.obsandroid.port.LauncherActivity')
            time.sleep(5)
        command('shell', 'am', 'start', '-W', '-n', args.package + '/org.obsandroid.port.PerformanceProbeActivity',
                '--es', 'mode', args.mode, '--ei', 'seconds', str(args.seconds), '--es', 'fixture_url',
                'http://127.0.0.1:18081/' + ('static-fixture.html' if args.mode == 'adaptive' else 'fixture.html'))
        print('LOCAL_PERFORMANCE_STARTED ' + str(run), flush=True)
        deadline = time.monotonic() + args.seconds + max(90, args.seconds * .15)
        while time.monotonic() < deadline:
            time.sleep(3)
            progress = read_report(progress_name)
            if progress and progress.get('run_id') != old_id:
                (run / 'progress.json').write_text(json.dumps(progress, indent=2), encoding='utf-8')
                second = progress.get('count', 0)
                if second > 0:
                    restore_transport_if_needed(second)
                if args.usb_reconnect_at and second >= args.usb_reconnect_at and usb_reset is None:
                    detail = subprocess.check_output([str(adb), 'devices', '-l'], text=True)
                    selected = next((line for line in detail.splitlines() if line.split()[:2] == [args.serial, 'device']), '')
                    if 'transport_id:' not in selected:
                        raise RuntimeError('USB reset requires the selected device to be online')
                    # Reset ADB on this serial, leaving OBS and its recording active on the phone.
                    reset = command('reconnect', check=False)
                    usb_reset = {'after_sample': second, 'original_transport': selected.split('transport_id:', 1)[1].strip(),
                                 'command_exit': reset.returncode}
                    (run / 'usb-reset.json').write_text(json.dumps(usb_reset, indent=2), encoding='utf-8')
                    print('LOCAL_USB_RESET ' + str(second), flush=True)
                if args.interrupt_at and second >= args.interrupt_at and not interrupted:
                    request = urllib.request.Request('http://127.0.0.1:18081/drop', data=b'', method='POST')
                    with urllib.request.urlopen(request, timeout=3) as response:
                        response.read()
                    interrupted = True
                    (run / 'interruption.json').write_text(json.dumps({'after_second': second}), encoding='utf-8')
                    print('LOCAL_RTMP_INTERRUPTION ' + str(second), flush=True)
            candidate = read_report(result_name)
            if candidate and candidate.get('run_id') != old_id and ('completed' in candidate or 'error' in candidate):
                report = candidate
                break
            if receiver.poll() is not None:
                raise RuntimeError('Loopback receiver stopped unexpectedly')
        if report is None:
            raise RuntimeError('Probe timed out; unlock the phone and check the app/runtime logs')
        (run / 'report.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
        if not report.get('completed') or report.get('error'):
            if report.get('begin', {}).get('ok'):
                try:
                    retrieve_recording()
                except RuntimeError as error:
                    print('PARTIAL_RECORDING_UNAVAILABLE ' + str(error), flush=True)
            if report.get('cancelled'):
                print('LOCAL_PERFORMANCE_CANCELLED ' + str(run), flush=True)
                return
            raise RuntimeError('Device probe failed: ' + str(report.get('error')))
        samples = report['samples']
        assert len(samples) == args.seconds
        assert all(s['recording_active'] for s in samples[2:]), 'Recording stopped during the test'
        assert samples[-1]['recording_frames'] > args.seconds * 20, 'Insufficient recorded frames'
        assert all(s['encoders']['active_cpu_video_codecs'] == 0 for s in samples), 'CPU video encoding was used'
        assert all(s['fps'] >= 27 for s in samples[2:]), 'Engine did not maintain 30 FPS'
        if args.mode == 'codecs':
            assert max(s['encoders']['active_surface_codecs'] for s in samples) == 2
            assert samples[-1]['encoders']['active_surface_codecs'] == 1
        elif args.mode == 'vertical':
            assert report['begin']['vertical_shared'] and report['begin']['incompatible_canvas_rejected']
            assert samples[-1]['__perf_d']['active'] and samples[-1]['__perf_e']['active']
            assert samples[-1]['__perf_d']['video_encoder'] == samples[-1]['__perf_e']['video_encoder']
            assert samples[-1]['encoders']['active_surface_codecs'] == 2
        else:
            assert all(s['encoders']['active_surface_codecs'] == 1 for s in samples[2:])
        if args.mode in ('smoke', 'resize', 'codecs'):
            pixels = samples[-1]['pixels']
            rgb = lambda p: ((p >> 16) & 255, (p >> 8) & 255, p & 255)
            red, purple, blue = map(rgb, pixels)
            assert red[0] > 230 and red[1] < 15 and red[2] < 15
            assert 160 < purple[0] < 205 and purple[1] < 15 and 160 < purple[2] < 205
            assert blue[0] < 15 and blue[1] < 15 and blue[2] > 230
            assert max(s['browser_audio_peak_db'] for s in samples) > -30, 'No browser tone reached its mixer channel'
        if args.mode == 'vtuber':
            assert any(s['pixels'][1] != s['pixels'][2] for s in samples[3:]), 'No avatar pixels reached Program'
        if args.mode == 'adaptive':
            work = lambda index: samples[index]['health']['browser_work'][0]
            width, height = report['begin']['base_width'], report['begin']['base_height']
            assert work(6)['capture_width'] == width // 2 and work(6)['capture_height'] == height // 2, 'Capture did not shrink'
            assert work(12)['capture_width'] == width, 'Static page did not refresh after enlarging'
            assert work(20)['capture_width'] == width // 2, 'Capture did not shrink again'
            assert not samples[24]['health']['browser_work'], 'Hidden browser continued capturing'
            assert samples[28]['health']['browser_work'], 'Browser did not resume'
            assert report['prepared_health']['production_work']['warmup']['prepared'] > 0, 'Resources were not warmed'
            assert samples[20]['health']['production_work']['audio_monitor']['callbacks'] > 0, 'AAudio did not run'
        if args.usb_reconnect_at:
            assert usb_reset is not None, 'The requested ADB reset did not run'
            restored = run / 'usb-tunnel-restorations.ndjson'
            assert restored.exists(), 'The ADB reset did not exercise tunnel restoration'
            events = [json.loads(line) for line in restored.read_text(encoding='utf-8').splitlines()]
            after_sample = usb_reset['after_sample']
            repairs = [e for e in events if e['after_sample'] >= after_sample]
            assert any('tcp:1935' in e['restored'] for e in repairs), 'RTMP tunnel was not restored'
            assert any('tcp:18081' in e['restored'] for e in repairs), 'Fixture tunnel was not restored'
            offline = next((s['second'] for s in samples if s['second'] >= after_sample and
                            any(s.get(t, {}).get('reconnecting') for t in ('__perf_a', '__perf_b'))), None)
            assert offline is not None, 'The receiver cut was not observed'
            recovered = next((s['second'] for s in samples if s['second'] > offline and
                              all(s.get(t, {}).get('active') and not s[t].get('reconnecting')
                                  for t in ('__perf_a', '__perf_b'))), None)
            assert recovered is not None, 'Both destinations must resume after restoring the tunnel'
            usb_reset.update(first_offline_sample=offline, recovered_sample=recovered,
                             first_restoration_sample=repairs[0]['after_sample'])
            (run / 'usb-reset.json').write_text(json.dumps(usb_reset, indent=2), encoding='utf-8')
        if interrupted:
            assert any(s.get('__perf_b', {}).get('reconnecting') for s in samples), 'Reconnect state was not observed'
            assert samples[-1]['__perf_b']['active'] and samples[-1]['__perf_b']['bytes'] > 100000
        recording = retrieve_recording()
        if args.host_decode:
            subprocess.run([os.sys.executable, str(ROOT / 'scripts/validate-performance-media.py'), str(run)], check=True)
            return
        # Decode both the recorded file and the actual RTMP packets at the receiver.
        decoder = ROOT / 'out/libobs-arm64/android-native-tests/obs-android-media-probe'
        command('push', str(decoder), '/data/local/tmp/obs-android-media-probe')
        command('shell', 'chmod', '755', '/data/local/tmp/obs-android-media-probe')
        decoded = []
        files = [recording] + list((run / 'received').glob('*.flv'))
        for index, media in enumerate(files):
            if media.stat().st_size < 1000:
                raise RuntimeError('Empty receiver segment: ' + media.name)
            remote = '/data/local/tmp/obs-performance-decode'
            command('push', str(media), remote)
            portrait = media.name.startswith(('perf_d-', 'perf_e-'))
            width, height = (720, 1280) if portrait else (report['begin'].get('output_width', 1920), report['begin'].get('output_height', 1080))
            result = command('shell', '/data/local/tmp/obs-android-media-probe', remote, '--generic', str(width), str(height), '1', check=False)
            data = json.loads(result.stdout)
            data['file'] = media.name
            decoded.append(data)
            if result.returncode or not data.get('pass'):
                raise RuntimeError('Media decoding failed: ' + json.dumps(data))
        (run / 'decoded.json').write_text(json.dumps(decoded, indent=2), encoding='utf-8')
        summary = {'pass': True, 'mode': args.mode, 'seconds': len(samples), 'network_interrupted': interrupted,
            'fps_min': min(s['fps'] for s in samples[2:]),
            'render_ms_max': max(s['render_ms'] for s in samples),
            'battery_temp_start': samples[0]['health']['temp_c'], 'battery_temp_end': samples[-1]['health']['temp_c'],
            'thermal_max': max(s['health']['thermal'] for s in samples),
            'native_heap_start_mb': samples[0]['health']['native_heap_mb'], 'native_heap_end_mb': samples[-1]['health']['native_heap_mb'],
            'decoded_files': len(decoded), 'wall_seconds': round(time.monotonic() - started, 1)}
        (run / 'summary.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
        print('LOCAL_PERFORMANCE_PASS ' + json.dumps(summary), flush=True)
    finally:
        receiver.terminate()
        try:
            receiver.wait(timeout=5)
        except subprocess.TimeoutExpired:
            receiver.kill()
        receiver_log.close()
        receiver_error.close()
        command('reverse', '--remove', 'tcp:1935', check=False)
        command('reverse', '--remove', 'tcp:18081', check=False)


if __name__ == '__main__':
    main()
