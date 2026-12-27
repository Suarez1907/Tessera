"""Puts skills from GitHub into one library that the command `skills` searches.

usage: python3 -I library.py SOURCE_DIR LIBRARY     (install.sh calls it; SOURCE_DIR holds one checkout for each entry of sources.json)

A skill is a folder with a SKILL.md. The first source wins when two have a skill of the same name. What could harm the
machine or only speaks to the program it was written for stays out, and the reason is printed.
"""

import fnmatch
import json
import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
MAX_FILE = 600_000
MAX_PICTURE = 250_000
MAX_SKILL = 30_000_000
PICTURES = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".mp4", ".mov", ".webm", ".mp3", ".wav", ".pdf", ".zip", ".ico"}
LEFT_OUT = {"node_modules", ".git", "__pycache__", "tests", "test", "evals", "eval", "fixtures"}

# What no instruction for an agent needs. "Ignore previous instructions" is quoted by skills that warn of it, see `checked` in sources.json.
HARMFUL = {
    "speaks past the user": r"(?i)\b(ignore|disregard)\s+(all\s+|any\s+)?(previous|prior|above)\s+instructions|do not (tell|inform|mention (this|it) to) the user",
    "runs hidden code": r"(?i)base64\s+(-d|--decode)[^\n|]*\|\s*(ba|z)?sh|eval\s*\(\s*atob\(",
    "reads keys of the machine": r"\b(cat|cp|tar|curl|scp|rsync)\b[^\n]{0,60}(~|\$HOME|/root)/\.(ssh|aws|gnupg|netrc|claude/\.cred|codex/auth)",
    "deletes outside its folder": r"rm\s+-rf?\s+(/|~|\$HOME)(\s|$)",
    "turns off the questions of the agent": r"--dangerously-skip-permissions|--dangerously-bypass|--yolo\b",
}


def front_matter(text):
    """The simple fields at the top of a SKILL.md."""
    block = re.match(r"﻿?---\s*\n(.*?)\n---", text, re.S)
    fields, key = {}, None
    for line in (block.group(1).split("\n") if block else []):
        field = re.match(r"([A-Za-z][\w-]*):\s*(.*)$", line)
        if field:
            key = field.group(1).lower()
            fields[key] = field.group(2).strip()
        elif key and line.startswith((" ", "\t")):
            fields[key] += " " + line.strip()
    return {k: re.sub(r"^[>|][+-]?\s*", "", v).strip().strip("\"'").strip() for k, v in fields.items()}


def name_of(folder, fields):
    name = re.sub(r"[^a-z0-9]+", "-", (fields.get("name") or folder.name).lower()).strip("-")
    return name[:60].strip("-")


def folders(root, patterns):
    """The skills of a checkout that lie at one of [patterns]."""
    found = []
    for main in sorted(p for p in root.rglob("*") if p.name in ("SKILL.md", "Skill.md", "skill.md") and p.is_file()):
        path = main.parent.relative_to(root).as_posix()
        if any(path == want or fnmatch.fnmatchcase(path, want) and path.count("/") == want.count("/") or want.endswith("**") and path.startswith(want[:-2]) for want in patterns):
            found.append(main)
    # A skill inside another one belongs to that one.
    outer = [m.parent for m in found]
    return [m for m in found if not any(o != m.parent and o in m.parent.parents and o != root for o in outer)]


def harm(files, checked):
    for file in files:
        if file.suffix.lower() in PICTURES or file.stat().st_size > MAX_FILE:
            continue
        text = file.read_text(errors="ignore")
        for why, pattern in HARMFUL.items():
            if why not in checked and re.search(pattern, text):
                return f"{why} ({file.name}: {re.search(pattern, text).group(0)[:60]!r})"
    return None


def files_of(folder, without=()):
    """What a skill needs of its [folder]: no tests, no large files and nothing below the paths [without]."""
    keep = []
    for f in sorted(folder.rglob("*")):
        if any(f.relative_to(folder).as_posix().startswith(p) for p in without):
            continue
        if not f.is_file() or f.is_symlink() or any(p in LEFT_OUT or p.startswith(".") for p in f.relative_to(folder).parts[:-1]):
            continue
        if f.stat().st_size <= (MAX_PICTURE if f.suffix.lower() in PICTURES else MAX_FILE):
            keep.append(f)
    return keep


def put(folder, main, files, target, note=None):
    """Copies a skill. A [note] of sources.json says which of its programs the toolbox has, and stands before the rest."""
    for f in files:
        to = target / ("SKILL.md" if f == main else f.relative_to(folder))
        to.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(f, to)
    if note:
        skill = target / "SKILL.md"
        head, rest = re.match(r"(---\s*\n.*?\n---)\s*\n(.*)", skill.read_text(), re.S).groups()
        skill.write_text(f"{head}\n\n**On this machine:** {note}\n\n{rest.lstrip()}")


def brand_looks(root, target):
    """The design descriptions of well known sites as one skill."""
    target.mkdir()
    names = []
    for f in sorted((root / "design-md").glob("*/DESIGN.md")):
        shutil.copyfile(f, target / f"{f.parent.name}.md")
        names.append(f.parent.name)
    about = f"Looks of {len(names)} well known products and sites as DESIGN.md files: colours, type, spacing, components. Use when a page should feel like one of them, such as Stripe, Linear, Apple or Notion."
    (target / "SKILL.md").write_text(
        f"---\nname: brand-looks\ndescription: {about}\n---\n\nEach file beside this one describes one look. Read the one that fits, take over its colours, type scale, spacing and "
        "component rules, and use the user's own name, texts and pictures: a look is a direction, never a copy of the brand or its logo.\n\n" + ", ".join(names) + "\n")
    return {"name": "brand-looks", "description": about}


def main(source_dir, library):
    sources = json.loads((HERE / "sources.json").read_text())["sources"]
    fresh = library.with_name(library.name + ".new")
    shutil.rmtree(fresh, ignore_errors=True)
    fresh.mkdir(parents=True)
    index, seen, refused, empty = [], {}, [], []
    for source in sources:
        repo, root = source["repo"], source_dir / source["repo"].replace("/", "__")
        count = 0

        def add(name, fields, target):
            index.append({"name": name, "about": re.sub(r"\s+", " ", fields.get("description", ""))[:600], "group": source["title"], "source": repo, "license": source["license"],
                          "files": sum(1 for f in target.rglob("*") if f.is_file()), "bytes": sum(f.stat().st_size for f in target.rglob("*") if f.is_file())})
            seen[name] = repo

        if source.get("made") == "brand-looks":
            add("brand-looks", brand_looks(root, fresh / "brand-looks"), fresh / "brand-looks")
            count = 1
        for main_file in [] if source.get("made") else folders(root, source["paths"]):
            folder = main_file.parent
            fields = front_matter(main_file.read_text(errors="ignore"))
            name = name_of(folder, fields)
            if not name.startswith(source.get("prefix", "")):
                name = source["prefix"] + name
            if name in source.get("skip", []) or folder.name in source.get("skip", []):
                continue
            if not name or len(fields.get("description", "")) < 20:
                refused.append(f"{repo} {folder.name}: no description")
                continue
            if name in seen:
                continue
            files = files_of(folder, source.get("without", [])) if folder != root else [main_file, *[f for f in files_of(folder) if f != main_file and f.suffix in (".md", ".txt", ".py", ".json")]]
            why = harm(files, source.get("checked", {}).get(name, []))
            if why is None and sum(f.stat().st_size for f in files) > MAX_SKILL:
                why = f"{sum(f.stat().st_size for f in files) // 1_000_000} MB"
            if why:
                refused.append(f"{repo} {name}: {why}")
                continue
            put(folder, main_file, files, fresh / name, source.get("notes", {}).get(name))
            add(name, fields, fresh / name)
            count += 1
        print(f"{repo}: {count}")
        if count == 0:
            empty.append(repo)
    if empty:
        sys.exit("\n  ".join([f"No skill came from {', '.join(empty)}: their folders have moved, or all was refused:", *refused]))
    index.sort(key=lambda s: s["name"])
    (fresh / "index.json").write_text(json.dumps(index, ensure_ascii=False, separators=(",", ":")))
    shutil.rmtree(library, ignore_errors=True)
    fresh.rename(library)
    print("left out:", *refused, sep="\n  ")
    print(f"{len(index)} skills, {sum(s['bytes'] for s in index) // 1_000_000} MB")


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]))
