#!/usr/bin/env python3
"""Converts films for the Y2's video player.

Output matches the old HandBrake "Y2 480p" preset: MP4, fitted inside 480x360,
x264 slow RF 23 main@3.0, at most 30 fps, AAC 160k stereo, an English .srt
beside the film (or burnt in when the film is not in English).

What changed after The Princess Diaries lost its sound at 69 minutes:
  * Sound and picture are made in two separate passes and then joined without
    re-encoding. The old single pass (a 4K HDR tone-map plus a DTS-HD MA
    decode in one ffmpeg) finished "ok" with the sound stopping partway through
    and nothing in the log. Made alone, the same sound track comes out whole.
  * Every film is checked before it reaches the card: sound and picture must
    both run to the source's length, within fifteen seconds. A short one fails
    loudly and is never copied.
  * Film sound is levelled to -16 LUFS (EBU R128, the level phones and podcasts
    use). A 5.1 mix folded to stereo is otherwise about 20 dB quieter than
    music, which is why films needed the volume near the top.

Usage:
  py tools/video/encode_for_y2.py "D:/Movies/Film/film.mkv" --name "Film (1999)" --dest I:/Videos/Films
  py tools/video/encode_for_y2.py --jobs jobs.tsv      # lines: source<TAB>dest folder<TAB>name
  py tools/video/encode_for_y2.py --check I:/Videos     # only report films whose sound is short
  py tools/video/encode_for_y2.py --fix-audio "I:/Videos/Films/x.mp4" --source "D:/.../x.mkv"
"""
import argparse
import glob
import json
import os
import shutil
import subprocess
import sys
import tempfile

FFMPEG = shutil.which("ffmpeg") or "ffmpeg"
FFPROBE = shutil.which("ffprobe") or "ffprobe"
TOLERANCE_S = 15.0
AUDIO_FILTER = "loudnorm=I=-16:TP=-1.5:LRA=11,aresample=48000"
# Films: x264 RF 23 and 160k sound. --tv: RF 26 and 96k, about a third smaller,
# which a sitcom on a 480x360 screen does not show.
QUALITY = {"crf": 23, "audio": "160k"}
TV_QUALITY = {"crf": 26, "audio": "96k"}
# Stops before the card is this full, so the player keeps room for its own files.
MIN_FREE_BYTES = 1_500_000_000


def run(cmd, **kw):
    r = subprocess.run(cmd, **kw)
    if r.returncode != 0:
        raise RuntimeError(f"ffmpeg failed ({r.returncode}): {' '.join(cmd[:6])} ...")
    return r


def probe(path):
    r = subprocess.run([FFPROBE, "-v", "error", "-show_streams", "-show_format", "-of", "json", path],
                       capture_output=True, text=True, encoding="utf-8")
    if r.returncode != 0:
        raise RuntimeError(f"ffprobe could not read {path}")
    return json.loads(r.stdout)


def lang(s):
    return (s.get("tags") or {}).get("language", "und")


def stream_seconds(path, kind):
    """Length of the first video or audio stream, read from the packets themselves."""
    r = subprocess.run([FFPROBE, "-v", "error", "-select_streams", f"{kind}:0", "-show_entries",
                        "stream=duration", "-of", "csv=p=0", path], capture_output=True, text=True)
    try:
        return float(r.stdout.strip().splitlines()[0])
    except (ValueError, IndexError):
        return 0.0


def check_lengths(path, expected=None):
    """Returns a problem description, or None when sound and picture both run the full length."""
    v, a = stream_seconds(path, "v"), stream_seconds(path, "a")
    if a <= 0:
        return "no sound track"
    # Sound running a little past the picture, or a few seconds short over the
    # credits, is normal; sound that stops well before the picture is the fault.
    if a < v - TOLERANCE_S:
        return f"sound {a / 60:.1f} min but picture {v / 60:.1f} min"
    if expected and min(v, a) < expected - TOLERANCE_S:
        return f"{min(v, a) / 60:.1f} min of a {expected / 60:.1f} min source"
    return None


def pick_streams(info):
    streams = info["streams"]
    video = next(s for s in streams if s["codec_type"] == "video"
                 and s.get("disposition", {}).get("attached_pic", 0) == 0)
    audios = [s for s in streams if s["codec_type"] == "audio"]
    if not audios:
        raise RuntimeError("source has no sound track")
    audio = next((s for s in audios if lang(s) == "eng"), audios[0])
    return video, audio


OTHER_LANGUAGES = ("spa", "fre", "fra", "ger", "deu", "ita", "por", "chi", "zho", "ara", "dut", "nld", "rus",
                   "kor", "jpn", "tur", "swe", "nor", "dan", "fin", "pol", "heb", "gre", "hun", "cze", "rum",
                   "vie", "tha", "ind", "may", "spanish", "french", "german", "italian", "portuguese",
                   "chinese", "arabic", "dutch", "russian", "korean", "japanese")
VIDEO_EXTS = (".mkv", ".mp4", ".avi", ".m4v", ".mov")


def _copy_as_utf8(src, dest):
    """Android's timed-text reader wants UTF-8; many .srt files are Windows-1252."""
    raw = open(src, "rb").read()
    for enc in ("utf-8-sig", "cp1252", "latin-1"):
        try:
            text = raw.decode(enc)
            break
        except UnicodeDecodeError:
            continue
    with open(dest, "w", encoding="utf-8", newline="") as f:
        f.write(text)


def english_srt(src, streams, dest):
    """An English text subtitle for src, written to dest as UTF-8. Looked for in order:
    a .srt named after the file (beside it, or in Subs/), any English .srt when the
    folder holds only this video, then an English text track inside the file.
    Image subtitles (Blu-ray PGS, DVD VobSub) cannot become .srt and are skipped."""
    folder = os.path.dirname(src)
    stem = os.path.splitext(os.path.basename(src))[0].lower()
    found = []
    for pattern in ("*.srt", "[Ss]ubs/*.srt", "[Ss]ubs/*/*.srt"):
        found += glob.glob(os.path.join(glob.escape(folder), pattern))
    videos = [p for p in os.listdir(folder) if p.lower().endswith(VIDEO_EXTS)]

    def tag(p):  # the part of the name that is not the video's own name
        name = os.path.basename(p).lower()
        return name[len(stem):] if name.startswith(stem) else name

    def english(p):
        t = tag(p)
        return any(k in t for k in ("eng", "english", ".en.", "_en.", "-en."))

    def usable(p):
        t = tag(p)
        if "forced" in t:  # only the foreign-language lines
            return False
        return english(p) or not any(k in t for k in OTHER_LANGUAGES)

    own = [p for p in found if os.path.basename(p).lower().startswith(stem)
           or stem in os.path.dirname(p).lower()]
    pool = [p for p in (own or (found if len(videos) == 1 else [])) if usable(p)]
    # English first, then plain over SDH (SDH still beats none), then the fullest file.
    pool.sort(key=lambda p: (not english(p), any(k in tag(p) for k in ("sdh", "hearing", ".cc.")),
                             -os.path.getsize(p)))
    if pool:
        _copy_as_utf8(pool[0], dest)
        return True
    text = [s for s in streams if s["codec_type"] == "subtitle" and s["codec_name"] in ("subrip", "ass", "mov_text")
            and "forced" not in (s.get("tags") or {}).get("title", "").lower()
            and not s.get("disposition", {}).get("forced", 0)]
    # English-tagged tracks, else untagged ones (many web releases leave the language blank).
    subs = [s for s in text if lang(s) == "eng"] or [s for s in text if lang(s) == "und"]
    subs.sort(key=lambda s: "sdh" in (s.get("tags") or {}).get("title", "").lower())
    if not subs:
        return False
    r = subprocess.run([FFMPEG, "-nostdin", "-v", "error", "-y", "-i", src,
                        "-map", f"0:{subs[0]['index']}", "-c:s", "srt", dest])
    return r.returncode == 0 and os.path.getsize(dest) > 0


def encode_audio(src, audio_index, out):
    run([FFMPEG, "-nostdin", "-v", "error", "-y", "-i", src, "-map", f"0:{audio_index}", "-vn",
         "-af", AUDIO_FILTER, "-ac", "2", "-c:a", "aac", "-b:a", QUALITY["audio"], out])


def encode(src, dest_dir, name, work):
    out = os.path.join(dest_dir, name + ".mp4")
    if os.path.exists(out):
        return "skip (already on the card)"
    info = probe(src)
    expected = float(info["format"].get("duration") or 0)
    video, audio = pick_streams(info)
    foreign = lang(audio) not in ("eng", "und")
    srt = os.path.join(work, "subs.srt")
    has_srt = english_srt(src, info["streams"], srt)

    chain = []
    if video.get("color_transfer") in ("smpte2084", "arib-std-b67"):
        # Shrunk first: tone-mapping a 4K frame in float is five times slower and no better at 480p.
        chain.append("scale=w=960:h=-2:flags=bilinear,zscale=t=linear:npl=100,format=gbrpf32le,"
                     "zscale=p=bt709,tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv")
    chain.append("scale=w=480:h=360:force_original_aspect_ratio=decrease:force_divisible_by=2:"
                 "flags=lanczos,setsar=1")
    if foreign and has_srt:
        chain.append("subtitles=subs.srt:force_style='FontSize=22,Outline=1'")
    chain.append("format=yuv420p")

    a_tmp, v_tmp, joined = (os.path.join(work, n) for n in ("a.m4a", "v.mp4", "out.mp4"))
    print("  sound ...", flush=True)
    encode_audio(src, audio["index"], a_tmp)
    print("  picture ...", flush=True)
    run([FFMPEG, "-nostdin", "-v", "error", "-stats", "-y", "-i", src, "-map", f"0:{video['index']}", "-an",
         "-vf", ",".join(chain), "-fpsmax", "30",
         "-c:v", "libx264", "-preset", "slow", "-crf", str(QUALITY["crf"]), "-profile:v", "main", "-level", "3.0",
         v_tmp],
        cwd=work)
    run([FFMPEG, "-nostdin", "-v", "error", "-y", "-i", v_tmp, "-i", a_tmp, "-map", "0:v:0", "-map", "1:a:0",
         "-c", "copy", "-map_chapters", "-1", "-map_metadata", "-1", "-metadata", f"title={name}",
         "-movflags", "+faststart", joined])
    problem = check_lengths(joined, expected)
    if problem:
        raise RuntimeError(f"not copied: {problem}")
    os.makedirs(dest_dir, exist_ok=True)
    shutil.copyfile(joined, out + ".part")
    os.replace(out + ".part", out)
    if has_srt and not foreign:
        shutil.copyfile(srt, os.path.join(dest_dir, name + ".srt"))
    note = " (subs burnt in)" if foreign and has_srt else " (+srt)" if has_srt else ""
    return f"ok {os.path.getsize(out) / 1e6:.0f} MB{note}"


def fix_audio(film, src, work):
    """Keeps a film's picture and replaces its sound with a fresh, whole, levelled track."""
    _, audio = pick_streams(probe(src))
    a_tmp, joined = os.path.join(work, "a.m4a"), os.path.join(work, "fixed.mp4")
    encode_audio(src, audio["index"], a_tmp)
    run([FFMPEG, "-nostdin", "-v", "error", "-y", "-i", film, "-i", a_tmp, "-map", "0:v:0", "-map", "1:a:0",
         "-c", "copy", "-map_chapters", "-1", "-map_metadata", "0", "-movflags", "+faststart", joined])
    problem = check_lengths(joined)
    if problem:
        raise RuntimeError(f"not replaced: {problem}")
    shutil.copyfile(joined, film + ".part")
    os.replace(film + ".part", film)
    return "ok"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sources", nargs="*")
    ap.add_argument("--name", help="title on the card, e.g. 'Notting Hill (1999)' (one source only)")
    ap.add_argument("--dest", default="I:/Videos/Films")
    ap.add_argument("--jobs", help="TSV: source, dest folder, name")
    ap.add_argument("--check", help="report films under this folder whose sound stops early")
    ap.add_argument("--fix-audio", help="a film on the card whose sound should be rebuilt")
    ap.add_argument("--source", help="the original file for --fix-audio")
    ap.add_argument("--tv", action="store_true", help="smaller files for TV episodes")
    ap.add_argument("--add-subs", action="store_true",
                    help="with --jobs: add a missing English .srt beside films already on the card")
    args = ap.parse_args()
    if args.add_subs:
        added = missing = 0
        with open(args.jobs, encoding="utf-8") as f:
            for line in f:
                if not line.strip() or line.startswith("#"):
                    continue
                src, folder, name = line.rstrip("\n").split("\t")
                film, srt = (os.path.join(folder, name + ext) for ext in (".mp4", ".srt"))
                if not os.path.exists(film) or os.path.exists(srt) or not os.path.exists(src):
                    continue
                info = probe(src)
                if lang(pick_streams(info)[1]) not in ("eng", "und"):
                    continue  # subtitles were burnt in
                if english_srt(src, info["streams"], srt):
                    added += 1
                    print("added  ", name)
                else:
                    missing += 1
                    print("none   ", name, "(no English text subtitles in the source)")
        print(f"{added} added, {missing} without")
        return 0
    if args.tv:
        QUALITY.update(TV_QUALITY)

    if args.check:
        bad = 0
        for path in sorted(glob.glob(os.path.join(args.check, "**", "*.mp4"), recursive=True)):
            problem = check_lengths(path)
            if problem:
                bad += 1
                print(f"SHORT  {path}: {problem}")
        print(f"{bad} film(s) with a problem")
        return 1 if bad else 0

    with tempfile.TemporaryDirectory(prefix="y2video-") as work:
        if args.fix_audio:
            if not args.source:
                ap.error("--fix-audio needs --source")
            print(args.fix_audio, "->", fix_audio(args.fix_audio, args.source, work))
            return 0
        jobs = []
        if args.jobs:
            with open(args.jobs, encoding="utf-8") as f:
                for line in f:
                    if line.strip() and not line.startswith("#"):
                        src, folder, name = line.rstrip("\n").split("\t")
                        jobs.append((src, folder, name))
        for src in args.sources:
            name = args.name if (args.name and len(args.sources) == 1) else \
                os.path.splitext(os.path.basename(src))[0]
            jobs.append((src, args.dest, name))
        if not jobs:
            ap.error("nothing to do")
        failed = 0
        for src, folder, name in jobs:
            print(name, flush=True)
            free = shutil.disk_usage(os.path.splitdrive(os.path.abspath(folder))[0] + os.sep).free
            if free < MIN_FREE_BYTES:
                print(f" -> STOPPED: only {free / 1e9:.1f} GB free on the card", flush=True)
                failed += 1
                break
            try:
                result = encode(src, folder, name, work)
            except Exception as ex:  # noqa: BLE001 - one bad film must not stop the rest
                result, failed = f"FAILED {ex}", failed + 1
            for leftover in os.listdir(work):
                os.remove(os.path.join(work, leftover))
            print(" ->", result, flush=True)
        print("all done" + (f", {failed} failed" if failed else ""))
        return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
