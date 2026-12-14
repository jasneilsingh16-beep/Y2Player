"""Turns picture subtitles (Blu-ray PGS, DVD VobSub) into an .srt with Tesseract.

Picture subtitles are images, so the Y2 cannot show them as text. ffmpeg draws the
subtitle track alone onto a blank canvas, ten times a second, and keeps only the
frames where the picture changes; each kept frame is read by Tesseract. A frame
with text starts a line; the next change (a new line or a blank) ends it.

Needs Tesseract (winget install UB-Mannheim.TesseractOCR).
"""
import os
import re
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

FFMPEG = shutil.which("ffmpeg") or "ffmpeg"
TESSERACT = shutil.which("tesseract") or r"C:\Program Files\Tesseract-OCR\tesseract.exe"
IMAGE_CODECS = ("hdmv_pgs_subtitle", "dvd_subtitle")
FPS = 10
MIN_CUE_S = 0.3


def available():
    return os.path.exists(TESSERACT)


def pick_image_track(streams, video):
    """The English picture-subtitle track that is not 'forced' (foreign lines only)."""
    tracks = [s for s in streams if s["codec_type"] == "subtitle" and s["codec_name"] in IMAGE_CODECS
              and (s.get("tags") or {}).get("language", "und") in ("eng", "und")
              and not s.get("disposition", {}).get("forced", 0)
              and "forced" not in (s.get("tags") or {}).get("title", "").lower()]
    tracks.sort(key=lambda s: ((s.get("tags") or {}).get("language") != "eng",
                               "sdh" in (s.get("tags") or {}).get("title", "").lower()))
    return tracks[0] if tracks else None


def canvas(track, video):
    w, h = track.get("width"), track.get("height")
    if isinstance(w, int) and isinstance(h, int) and w > 0 and h > 0:
        return w, h
    if track["codec_name"] == "dvd_subtitle":
        return 720, 576 if (video.get("height") or 480) > 480 else 480
    return video.get("width") or 1920, video.get("height") or 1080


def _clean(text):
    lines = []
    for line in text.replace("\f", "").splitlines():
        line = line.strip()
        if not line:
            continue
        line = re.sub(r"^[|]\s*", "I ", line)          # a lone capital I read as a bar
        line = re.sub(r"(?<=\s)[|](?=\s)", "I", line)
        line = line.replace("|", "I").replace("’", "'").replace("‘", "'")
        if re.fullmatch(r"[\W_]{1,3}", line):            # specks
            continue
        lines.append(line)
    return "\n".join(lines[:3])


def _stamp(seconds):
    ms = int(round(seconds * 1000))
    h, ms = divmod(ms, 3_600_000)
    m, ms = divmod(ms, 60_000)
    s, ms = divmod(ms, 1000)
    return f"{h:02}:{m:02}:{s:02},{ms:03}"


def ocr_to_srt(src, track, video, dest, work):
    """Returns the number of lines written (0 means nothing readable was found)."""
    w, h = canvas(track, video)
    frames = os.path.join(work, "ocr")
    shutil.rmtree(frames, ignore_errors=True)
    os.makedirs(frames)
    # Long films: the colour source runs until the subtitle track ends.
    graph = (f"[1:v][0:{track['index']}]overlay=eof_action=endall,"
             f"scale=w=1600:h=-2,mpdecimate=hi=512:lo=256:frac=0,format=gray,negate,showinfo")
    log = os.path.join(work, "ocr-frames.txt")
    with open(log, "w", encoding="utf-8") as err:
        r = subprocess.run([FFMPEG, "-nostdin", "-v", "info", "-i", src,
                            "-f", "lavfi", "-i", f"color=black:s={w}x{h}:r={FPS}",
                            "-filter_complex", graph, "-fps_mode", "vfr",
                            os.path.join(frames, "f%06d.png")], stderr=err)
    if r.returncode != 0:
        raise RuntimeError("could not draw the picture subtitles")
    times = [float(t) for t in re.findall(r"pts_time:([0-9.]+)", open(log, encoding="utf-8").read())]
    images = sorted(os.listdir(frames))
    times = times[:len(images)]

    def read(name):
        out = subprocess.run([TESSERACT, os.path.join(frames, name), "stdout", "--psm", "6", "-l", "eng"],
                             capture_output=True, text=True, encoding="utf-8", errors="replace")
        return _clean(out.stdout)

    with ThreadPoolExecutor(max_workers=max(2, (os.cpu_count() or 4) - 2)) as pool:
        texts = list(pool.map(read, images))

    cues = []
    for i, text in enumerate(texts):
        if not text:
            continue
        start = times[i]
        end = times[i + 1] if i + 1 < len(times) else start + 3
        if cues and cues[-1][2] == text and abs(cues[-1][1] - start) < 0.2:
            cues[-1][1] = end                       # same line redrawn
        elif end - start >= MIN_CUE_S:
            cues.append([start, end, text])
    with open(dest, "w", encoding="utf-8") as f:
        for n, (start, end, text) in enumerate(cues, 1):
            f.write(f"{n}\n{_stamp(start)} --> {_stamp(end)}\n{text}\n\n")
    shutil.rmtree(frames, ignore_errors=True)
    return len(cues)


if __name__ == "__main__":
    # Manual use: py ocr_subs.py SOURCE OUT.srt
    import json
    import tempfile
    src, dest = sys.argv[1], sys.argv[2]
    info = json.loads(subprocess.run([shutil.which("ffprobe") or "ffprobe", "-v", "error", "-show_streams",
                                      "-of", "json", src], capture_output=True, text=True).stdout)
    video = next(s for s in info["streams"] if s["codec_type"] == "video")
    track = pick_image_track(info["streams"], video)
    if not track:
        sys.exit("no English picture subtitles")
    with tempfile.TemporaryDirectory() as work:
        print(ocr_to_srt(src, track, video, dest, work), "lines")
