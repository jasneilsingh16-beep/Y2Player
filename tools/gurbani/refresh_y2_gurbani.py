#!/usr/bin/env python3
"""Writes a new sggs.db from the one on the card, without the whole Gurbani App.

    python refresh_y2_gurbani.py OLD_DB GURBANI_APP SHABADOS_DB OUT_DB
        [--titles .titles.json] [--files list.txt] [--overrides overrides.tsv] [--check to-check.csv]

OLD_DB       Y2Player/Gurbani/sggs.db as build_y2_gurbani.py wrote it: the lines, the
             shabads and which recording is which. Never changed.
GURBANI_APP  read only: exports/y2-text/gurbani-text.sqlite (the English, corrected) and
             app/sehaj-paath/data (the banis in the order they are read or sung, and the
             English pad arth).
SHABADOS_DB  the Shabad OS database: Prof. Sahib Singh's own Punjabi pad arth, line by line.
--files      every recording on the card, one path a line, so that ones the old file does
             not know are matched too.

Adds three tables the player reads when they are there:
  pads          seq, pad arth, 'en' or 'pa' (Punjabi where there is no English)
  bani_lines    each bani written out in order, with the part of it a line is in
  track_banis   recordings that are a whole bani; follows is 0 where the page cannot
                keep up with the singing (Asa Di Vaar, with shabads between its pauris)
Nothing is retyped: each string is copied from one of the files above.
"""
import argparse
import csv
import glob
import json
import os
import re
import sqlite3
import sys
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_y2_gurbani as base  # noqa: E402

GUESS_SCORE = .45          # below this the best guess is no better than none
MAX_CHOICES = 4
TENTH = "Guru Gobind Singh Ji"
BANI_FILES = {
    "asavaar": ("b-asa-ki-var.json", "Asa Di Vaar", 0),
    "rehras": ("b-rehras-sahib.json", "Rehras Sahib", 1),
    "jaap": ("b-jaap-sahib.json", "Jaap Sahib", 1),
    "chaupai": ("b-benti-chaupai-sahib.json", "Benti Chaupai Sahib", 1),
    "savaiye": ("b-tav-prasad-savaiye.json", "Tav Prasad Savaiye", 1),
    "ardas": ("b-ardas.json", "Ardas", 1),
    "anand": ("b-anand-sahib.json", "Anand Sahib", 1),
}
VAAR = re.compile(r"\baa?saa?[ _-]*(?:di|ki|ke|kee|dee|de|the)?[ _-]*v+a+r\b", re.I)
WHOLE = [  # a title that is the bani's name and a note or two, as in bani_of
    ("rehras", r"(?:so ?dar(?: di)? )?reh[ie]?ra+s(?: sahib)?"),
    ("jaap", r"jaap(?: sahib| ji sahib)"),
    ("chaupai", r"(?:kabi?yo?|benti )?(?:benti )?cha?u?pa+[iey]+(?: sahib)?"),
    ("savaiye", r"(?:tav|tva|twa)[ -]?p(?:a?ra|ar)sad(?:i)? (?:sa?[vw]a+i?[iy]a?e?y?e?)"),
    ("ardas", r"arda+s"),
]


def bani_named(name, nitnem):
    """The bani a recording's name says it is, or None."""
    plain = re.sub(r"\(.*?\)|\[.*?\]", " ", name)
    plain = re.sub(r"[^A-Za-z0-9 -]", " ", plain).strip().lower()
    plain = re.sub(r"\s+", " ", plain)
    if VAAR.search(plain) and not re.search(r"\b(shabads?|katha|vichar|viakhya|kavita)\b", plain):
        return "asavaar"
    for key, pattern in WHOLE:
        pattern = rf"(?:{pattern})"
        if nitnem and re.search(rf"\b{pattern}\b", plain):
            return key
        if re.fullmatch(rf"(?:sri )?{pattern}(?: (?:sahib|ji|path|paath|full|complete|slow|fast|new|v?\d+))*", plain):
            return key
    return None


def main():
    cli = argparse.ArgumentParser()
    for name in ("old", "app", "shabados", "out"):
        cli.add_argument(name)
    for name in ("--titles", "--files", "--overrides", "--check"):
        cli.add_argument(name)
    arg = cli.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    data = os.path.join(arg.app, "app", "sehaj-paath", "data")

    # ---- the text: the card's lines, with the corrected English
    old = sqlite3.connect(f"file:{arg.old}?mode=ro", uri=True)
    rows = [dict(zip(("seq", "id", "ang", "kind", "gurmukhi", "english", "nosrc", "section", "author", "shabad"), r))
            for r in old.execute("SELECT seq,id,ang,kind,gurmukhi,english,nosrc,section,author,shabad FROM lines ORDER BY seq")]
    by_id = {r["id"]: r for r in rows}
    text = sqlite3.connect(f"file:{os.path.join(arg.app, 'exports', 'y2-text', 'gurbani-text.sqlite')}?mode=ro", uri=True)
    changed = Counter()
    for line_id, gurmukhi, english, nosrc in text.execute("SELECT id, gurmukhi, english, nosrc FROM lines"):
        row = by_id[line_id]
        assert row["gurmukhi"] == gurmukhi, f"the Gurmukhi of {line_id} differs"
        if english.strip():
            changed["corrected"] += english != row["english"]
            row["english"], row["nosrc"] = english, nosrc
    book = {}
    for path in glob.glob(os.path.join(data, "a[0-9]*.json")):
        for ang in json.load(open(path, encoding="utf-8")).values():
            for r in ang:
                book[r[4]] = r
    for path in glob.glob(os.path.join(data, "b-*.json")):
        for r in json.load(open(path, encoding="utf-8"))["rows"]:
            book.setdefault(r[4], r)
    for row in rows:
        if not row["english"].strip() and book.get(row["id"], ("", "", ""))[2].strip():
            row["english"], row["nosrc"] = book[row["id"]][2], book[row["id"]][3]
            changed["was missing"] += 1
    print("English:", dict(changed), "still missing", sum(not r["english"].strip() for r in rows))

    # ---- pad arth: English where it exists, else Prof. Sahib Singh's Punjabi
    pads = {}
    sos = sqlite3.connect(f"file:{arg.shabados}?mode=ro", uri=True)
    for line_id, extra in sos.execute(
            "SELECT line_id, additional_information FROM translations WHERE translation_source_id = 6"):
        arth = (json.loads(extra or "{}") or {}).get("arth") or ""
        if line_id in by_id and by_id[line_id]["kind"] in "TR" and arth.strip():
            pads[line_id] = (re.sub(r"\s+", " ", arth).strip(), "pa")
    for path in glob.glob(os.path.join(data, "s[0-9]*.json")):
        study = json.load(open(path, encoding="utf-8"))
        for ang in study.values() if isinstance(study, dict) else ():
            for line_id, notes in ang.items() if isinstance(ang, dict) else ():
                for note in notes:
                    if note[0] == "pad" and note[1].strip() and line_id in by_id:
                        pads[line_id] = (re.sub(r"\s+", " ", note[1]).strip(), "en")
    print("pad arth:", Counter(lang for _, lang in pads.values()), "of", sum(r["kind"] in "TR" for r in rows), "tuks")

    # ---- the banis, written out
    bani_lines, labels = [], {}
    for key, (name, label, follows) in BANI_FILES.items():
        with open(os.path.join(data, name), encoding="utf-8") as f:
            listed = json.load(f)["rows"]
        labels[key] = (label, follows)
        # Each part of the Vaar opens with its chhant; a part ends with its pauri.
        part, in_pauri, last_author = (1 if key == "asavaar" else 0), False, ""
        for r in listed:
            kind, gurmukhi, english, nosrc, line_id, ang = r[:6]
            own = by_id.get(line_id) if ang else None
            if own:
                assert own["gurmukhi"] == gurmukhi, f"{key}: {line_id} differs"
            if key == "asavaar":
                # The next chhant follows the pauri straight on, with no heading of its own.
                if in_pauri and (kind in "HMB" or ang < 462):
                    part, in_pauri = part + 1, False
                if kind == "H" and gurmukhi.startswith("ਪਉੜੀ"):
                    in_pauri = True
            author = own["author"] if own else ("" if key == "ardas" else TENTH)
            section = own["section"] if own else ("Ardas" if key == "ardas" else "Dasam Granth")
            pad = pads.get(line_id, ("", ""))
            bani_lines.append((key, None, line_id, ang, kind,
                               gurmukhi, english, nosrc, section, author, pad[0], pad[1], part))
    counted = defaultdict(int)
    numbered = []
    for line in bani_lines:
        numbered.append((line[0], counted[line[0]], *line[2:]))
        counted[line[0]] += 1
    bani_lines = numbered
    # Anand Sahib as it closes a divan: the first five pauris and the last (Sikh Rehat Maryada).
    anand, pauri, short = [b for b in bani_lines if b[0] == "anand"], 1, []
    for line in anand:
        if pauri <= 5 or pauri == 40:
            short.append(("anand-divan", len(short), *line[2:]))
        if re.search(r"॥[੦-੯]+॥\s*$", line[5]):
            pauri += 1
    assert pauri == 41, pauri
    bani_lines += short
    labels["anand-divan"] = ("Anand Sahib", 1)
    print("banis:", Counter(b[0] for b in bani_lines), "Asa Di Vaar parts", max(b[12] for b in bani_lines if b[0] == "asavaar"))

    # ---- the recordings
    units = [(a, b) for _, a, b in old.execute("SELECT shabad, first_seq, last_seq FROM shabads ORDER BY shabad")]
    seq_of = {r["id"]: r["seq"] for r in rows}
    known = {r[0]: r for r in old.execute("SELECT path,kind,first_seq,last_seq,focus_seq,label,confident FROM tracks")}
    old_choices = defaultdict(list)
    for path, seq in old.execute("SELECT path, focus_seq FROM candidates ORDER BY path, rank"):
        old_choices[path].append(seq)
    titles = {}
    if arg.titles:
        for key, title in json.load(open(arg.titles, encoding="utf-8")).items():
            path = key.rsplit("|", 2)[0].replace("\\", "/")
            titles[re.sub(r"^[A-Za-z]:/", "", path)] = title
    if arg.check:
        for r in list(csv.reader(open(arg.check, encoding="utf-8-sig")))[1:]:
            titles.setdefault(r[0], r[1])
    overrides = base.read_overrides(arg.overrides) if arg.overrides else {}
    paths = list(known)
    if arg.files:
        listed = [p.strip().replace("\\", "/") for p in open(arg.files, encoding="utf-8-sig") if p.strip()]
        listed = [p for p in listed if os.path.splitext(p)[1].lower() in base.AUDIO]
        gone = set(known) - set(listed)
        print("recordings:", len(listed), "new to this file", len(set(listed) - set(known)), "no longer on the card", len(gone))
        paths = listed
    matcher = base.Matcher(rows, units)
    tracks, track_banis, candidates, unsure, counts = [], [], [], [], Counter()
    for path in paths:
        low, name = path.lower(), os.path.basename(path).rsplit(".", 1)[0]
        stem = name.split(" - ")[0]
        nitnem = low.startswith("nitnem/")
        spoken = any(low.startswith(f"{s}/") for s in base.SPOKEN) or low.startswith("sehaj paath/")
        chosen = overrides.get(low)
        if chosen == "-":
            if path in known:
                tracks.append(known[path])
            continue
        if not spoken:
            bani = bani_named(name if nitnem else stem, nitnem) or (bani_named(titles[path], False) if path in titles else None)
            if bani is None and path in known and known[path][1] == "bani" and not nitnem and "anand" in low:
                bani = "anand" if re.search(r"\b(path|paath|full|complete)\b", low) else "anand-divan"
            if bani:
                track_banis.append((path, bani, *labels[bani]))
                counts[f"bani {bani}"] += 1
                # Read by a player without the new tables: the Vaar's own angs, or nothing.
                if path in known and known[path][1] == "bani":
                    tracks.append(known[path])
                continue
        row = known.get(path)
        if row and row[1] != "shabad":
            tracks.append(row)
            counts[row[1]] += 1
            continue
        if spoken or nitnem:
            continue
        title = titles.get(path) or stem
        words, ranked = matcher.match(title)
        both = sorted(((.6 * s + .4 * max(matcher.strict_score(t, q) for t in matcher.last_texts), q)
                       for s, q in ranked), reverse=True)
        focus, sure = (row[4], bool(row[6])) if row else (None, False)
        if focus is None and both:
            if both[0][0] < GUESS_SCORE:
                counts["no guess worth showing"] += 1
                continue
            focus = both[0][1]
        if focus is None:
            counts["no words of Gurbani in the title"] += 1
            continue
        choices, units_seen = [], set()
        for seq in [focus] + old_choices.get(path, []) + [q for s, q in both if s >= GUESS_SCORE]:
            unit = rows[seq]["shabad"]
            if unit not in units_seen and len(choices) < MAX_CHOICES:
                units_seen.add(unit)
                choices.append(seq)
        a, b = units[rows[focus]["shabad"]]
        tracks.append((path, "shabad", a, b, focus, None, int(sure)))
        candidates += [(path, rank, seq, rows[seq]["id"], None) for rank, seq in enumerate(choices)] if len(choices) > 1 else []
        counts["certain" if sure else "best guess"] += 1
        if not sure:
            unsure.append((path, title, *(f"{rows[s]['id']} · Ang {rows[s]['ang']} · {rows[s]['gurmukhi']}" for s in choices)))

    base.write_db(arg.out, rows, units, tracks, candidates)
    con = sqlite3.connect(arg.out)
    con.executescript("""
        CREATE TABLE pads (seq INTEGER PRIMARY KEY, pad TEXT, lang TEXT);
        CREATE TABLE bani_lines (bani TEXT, pos INTEGER, id TEXT, ang INTEGER, kind TEXT, gurmukhi TEXT, english TEXT,
            nosrc INTEGER, section TEXT, author TEXT, pad TEXT, lang TEXT, part INTEGER, PRIMARY KEY (bani, pos));
        CREATE TABLE track_banis (path TEXT PRIMARY KEY COLLATE NOCASE, bani TEXT, label TEXT, follows INTEGER);
    """)
    con.executemany("INSERT INTO pads VALUES (?,?,?)", [(seq_of[i], *p) for i, p in pads.items()])
    con.executemany("INSERT INTO bani_lines VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", bani_lines)
    con.executemany("INSERT INTO track_banis VALUES (?,?,?,?)", track_banis)
    con.execute("UPDATE info SET value = '3' WHERE key = 'version'")
    con.commit()
    con.execute("VACUUM")
    con.close()
    with open(os.path.join(os.path.dirname(arg.out) or ".", "to-check.csv"), "w", newline="", encoding="utf-8-sig") as f:
        w = csv.writer(f)
        w.writerow(["path", "title", "best", "second", "third", "fourth"])
        w.writerows(sorted(unsure))
    print("recordings:", dict(counts))


if __name__ == "__main__":
    main()
