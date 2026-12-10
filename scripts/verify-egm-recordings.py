#!/usr/bin/env python3
"""Validate files produced by the isolated production-engine stop/restart regression."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    ffprobe = shutil.which("ffprobe")
    if not ffprobe:
        raise SystemExit("ffprobe is required to validate the recorded MP4 files")
    report = json.loads(args.report.read_text(encoding="utf-8-sig"))
    paths = report.get("recording_files", [])
    if len(paths) != 2:
        raise SystemExit("The regression must produce two distinct recordings")
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        raise SystemExit("ffmpeg is required to validate the encoded frame colors")
    results = []
    for source in paths + report.get("p2_muxer_files", []):
        if Path(source).suffix not in (".mp4", ".mkv", ".ts") or "/org.obsandroid.port.egmtest/" not in source:
            raise SystemExit("Refusing to read a file outside the regression package")
        local = args.report.parent / Path(source).name
        payload = subprocess.check_output([
            args.adb, "-s", args.serial, "exec-out", "run-as",
            "org.obsandroid.port.egmtest", "cat", source,
        ])
        local.write_bytes(payload)
        probe = json.loads(subprocess.check_output([
            ffprobe, "-v", "error", "-count_packets", "-show_streams",
            "-show_format", "-of", "json", str(local),
        ]))
        streams = probe.get("streams", [])
        video = [s for s in streams if s.get("codec_type") == "video"]
        audio = [s for s in streams if s.get("codec_type") == "audio"]
        if len(video) != 1 or len(audio) != report["recording_tracks"] - 1:
            raise SystemExit(f"Wrong track count in {local.name}: {len(video)} video, {len(audio)} audio")
        if float(probe["format"]["duration"]) <= 0.2 or any(int(s.get("nb_read_packets", 0)) <= 0 for s in streams):
            raise SystemExit(f"Empty or incomplete recording: {local.name}")
        pixels = subprocess.check_output([
            ffmpeg, "-v", "error", "-i", str(local), "-frames:v", "1",
            "-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1",
        ])
        width, height = video[0]["width"], video[0]["height"]
        center = ((height // 2) * width + width // 2) * 3
        rgb = list(pixels[center:center + 3])
        if len(rgb) != 3 or rgb[2] < 150 or rgb[0] > 50 or rgb[1] > 50:
            raise SystemExit(f"Wrong compositor/encoder pixels in {local.name}: {rgb}")
        results.append({"file": str(local), "bytes": len(payload), "center_rgb": rgb, "probe": probe})
    (args.report.parent / "ffprobe-recordings.json").write_text(
        json.dumps({"pass": True, "recordings": results}, indent=2) + "\n", encoding="utf-8")
    print("RECORDING_DECODE_PASS: finalized MP4/MKV/TS, decoded video colors and all selected audio tracks")


if __name__ == "__main__":
    main()
