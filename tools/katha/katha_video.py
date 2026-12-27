#!/usr/bin/env python3
"""Turns katha audio and an English .srt into a video for the Y2.

    python katha_video.py part01.mp3 part01.srt "Japji Sahib 01.mp4" --title "Japji Sahib, part 1"

The Y2 shows subtitles only on videos, and small. Here the words are the picture:
large type on a dark, warm page, one subtitle at a time. Lines in Gurmukhi inside a
subtitle are set larger, in the player's own Gurmukhi font. Needs ffmpeg and Pillow
(with Raqm, for Gurmukhi). An hour comes to about 38 MB.
"""
import argparse, os, re, subprocess, tempfile
from PIL import Image, ImageDraw, ImageFont

W, H, SIDE, FPS = 480, 360, 24, 5
FONTS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../app/src/main/assets/fonts")
PAGE, INK, SOFT, FAINT = "#14100C", "#E9D9BF", "#D9A35F", "#8C7A62"
GURMUKHI = re.compile(r"[\u0A00-\u0A7F]")


def font(name, size):
    return ImageFont.truetype(os.path.join(FONTS, name), size, layout_engine=ImageFont.Layout.RAQM)


def cues(path):
    """[(start, end, text)] in seconds."""
    def seconds(stamp):
        h, m, s = stamp.strip().replace(",", ".").split(":")
        return int(h) * 3600 + int(m) * 60 + float(s)
    found = []
    for block in re.split(r"\n\s*\n", open(path, encoding="utf-8-sig").read().replace("\r", "").strip()):
        lines = block.split("\n")
        at = next((i for i, line in enumerate(lines) if "-->" in line), None)
        if at is None:
            continue
        start, end = (seconds(part.split()[0] if part.split() else "0:0:0") for part in lines[at].split("-->"))
        text = "\n".join(line.strip() for line in lines[at + 1:] if line.strip())
        if text and end > start:
            found.append((start, end, text))
    return sorted(found)


def wrap(text, face, width):
    lines, line = [], ""
    for word in text.split():
        longer = (line + " " + word).strip()
        if face.getlength(longer) <= width or not line:
            line = longer
        else:
            lines.append(line)
            line = word
    return lines + ([line] if line else [])


def page(text, title):
    image = Image.new("RGB", (W, H), PAGE)
    draw = ImageDraw.Draw(image)
    if title:
        draw.text((SIDE, H - 14), title, font=font("inter_medium.ttf", 14), fill=FAINT, anchor="ls")
    english = " ".join(line for line in text.split("\n") if not GURMUKHI.search(line))
    bani = [line for line in text.split("\n") if GURMUKHI.search(line)]
    for size in (34, 31, 28, 25, 22, 20):
        rows = []
        for line in bani:
            face = font("gurmukhi_semibold.ttf", size + 4)
            rows += [(row, face, SOFT, (size + 4) * 1.4) for row in wrap(line, face, W - 2 * SIDE)]
        face = font("inter_medium.ttf", size)
        rows += [(row, face, INK, size * 1.32) for row in wrap(english, face, W - 2 * SIDE)]
        tall = sum(row[3] for row in rows)
        if tall <= H - 64:
            break
    y = (H - 24 - tall) / 2
    for row, face, colour, step in rows:
        draw.text((SIDE, y + step * .76), row, font=face, fill=colour, anchor="ls")
        y += step
    return image


def length(path):
    return float(subprocess.check_output(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path]).strip())


def build(sound, subtitles, out, title=""):
    total, items = length(sound), cues(subtitles)
    if not items:
        raise SystemExit("no subtitles in " + subtitles)
    with tempfile.TemporaryDirectory() as work:
        script, at = ["ffconcat version 1.0"], 0.0

        def add(name, until):
            nonlocal at
            # Whole frames, so an hour of rounding does not drift from the voice.
            frames = round(until * FPS) - round(at * FPS)
            if frames > 0:
                script.extend([f"file '{name}'", f"duration {frames / FPS:.3f}"])
                at = round(until * FPS) / FPS

        page("", title).save(os.path.join(work, "blank.png"))
        for index, (start, end, text) in enumerate(items):
            following = items[index + 1][0] if index + 1 < len(items) else total
            if start > at:
                add("blank.png", start)
            page(text, title).save(os.path.join(work, f"{index}.png"))
            # Words stay up through a short pause rather than blinking.
            add(f"{index}.png", min(following, total) if following - end < 2.0 else min(end + .6, total))
        add("blank.png", total)
        script.append(script[-2])
        listing = os.path.join(work, "list.txt")
        open(listing, "w").write("\n".join(script))
        subprocess.check_call([
            "ffmpeg", "-y", "-v", "error", "-f", "concat", "-safe", "0", "-i", listing, "-i", sound,
            "-map", "0:v", "-map", "1:a", "-r", str(FPS), "-c:v", "libx264", "-preset", "medium", "-tune", "stillimage",
            "-crf", "24", "-profile:v", "main", "-level", "3.0", "-pix_fmt", "yuv420p", "-g", str(FPS * 10),
            "-af", "loudnorm=I=-16:TP=-1.5:LRA=11", "-ar", "44100", "-ac", "1", "-c:a", "aac", "-b:a", "64k",
            "-t", f"{total:.3f}", "-movflags", "+faststart", out])
    made = length(out)
    if abs(made - total) > 1.0:
        raise SystemExit(f"{out} runs {made:.1f} s, the sound {total:.1f} s")
    print(f"{out}: {made / 60:.1f} min, {os.path.getsize(out) / 1e6:.0f} MB, {len(items)} subtitles")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("sound"); parser.add_argument("subtitles"); parser.add_argument("out")
    parser.add_argument("--title", default="")
    options = parser.parse_args()
    build(options.sound, options.subtitles, options.out, options.title)
