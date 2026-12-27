#!/usr/bin/env python3
"""Puts the film skills into the studio: skills.py SOURCES SKILLS. SOURCES has the checkouts that install.sh made.

Each file of skills/ names one: what it is for (the model reads `description`, the user `about`), where it comes from, and what
is different in this studio. That text stands first in its SKILL.md; with `body: yes` the original follows.
"""

import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCES, SHELF = map(Path, sys.argv[1:3])

HYPERFRAMES = """This is a guide of HyperFrames, the engine of this studio. Its commands have other names here: `film blocks WORDS` and `film add NAME` for `npx hyperframes catalog` and `add`, `film shots 1.2 3` for `snapshot`, `film check` for `check` and `lint`, `film music` and `film sfx` for /media-use. Its other commands, its Studio, sub-composition files and questions to the person do not exist here: decide yourself. finish renders."""


def parts(text):
    """The head and the body of a file with front matter."""
    match = re.match(r"---\n(.*?)\n---\n?(.*)", text, re.S)
    return (match.group(1), match.group(2)) if match else ("", text)


def copy(source, target, *names):
    for name in names or [""]:
        start, end = source / name, target / name
        if start.is_dir():
            shutil.copytree(start, end, dirs_exist_ok=True)
        else:
            end.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(start, end)


def hyperframes(folder, guide):
    root = SOURCES / "hyperframes/skills/hyperframes/references"
    for page in root.glob("*.md"):
        if page.stem not in ("plugin-installation", "skill-lifecycle", "review", "storyboard-format"):
            copy(root, folder / "references", page.name)
    (folder / "references" / guide).unlink(missing_ok=True)
    text = (root / guide).read_text()
    text = re.sub(r"\.\./([\w-]+\.md)", r"references/\1", text) if "/" in guide else re.sub(r"`([\w-]+\.md)`", r"`references/\1`", text)
    return HYPERFRAMES + "\n\n", text


def huashu(folder):
    skill = SOURCES / "huashu/skills/huashu-motion"
    copy(skill, folder, *(f"references/{n}" for n in (
        "library", "director.md", "visual-direction.md", "colour.md", "rhythm.md", "depth.md", "punch-up.md", "talking-head.md", "product-demo-continuity.md")))
    return "", ""


def anidoodle(folder):
    # The engine itself stands in the tools, where its libraries are.
    skill = SOURCES / "anidoodle/skills/anidoodle"
    copy(skill, folder, "references", "styles")
    return "", (skill / "SKILL.md").read_text()


def papercraft(folder):
    skill = SOURCES / "papercraft/skills/papercraft"
    copy(skill, folder, "references", "assets/lib/paperkit-2d.js", "assets/lib/paper-motion.js")
    return "", (skill / "SKILL.md").read_text()


def bang(folder):
    skill = SOURCES / "bang"
    copy(skill, folder, "references/explainer.md", "references/anti-ppt.md", "references/kartun-panggung.md")
    (folder / "starters").mkdir(parents=True)
    for name in ("kartun", "jurnalisme", "sketsa", "katalog", "panggung", ""):
        text = (skill / "assets" / f"starter-explainer{'-' if name else ''}{name}.html").read_text()
        (folder / "starters" / f"{name or 'explainer'}.html").write_text(for_the_studio(text))
    return "", ""


def for_the_studio(page):
    """A starter plays itself in a window. Here the engine asks for one moment after the other."""
    fonts = [f.replace("+", " ") for f in dict.fromkeys(re.findall(r"family=([A-Z][^&:\"]*)", page))]
    page = re.sub(r"<link[^>]+(?:googleapis|gstatic)[^>]*>\n?", "", page)
    links = "\n".join(f'<link rel="stylesheet" href="assets/fonts/{f.lower().replace(" ", "-")}.css">' for f in fonts)
    page = page.replace("<style>", f"{links}\n<style>", 1)
    page = re.sub(r"https://[^\"']+/gsap(?:\.min)?\.js", "vendor/gsap.min.js", page)
    page = re.sub(r"<!doctype html>", "<!doctype html>\n<!-- Fonts: " + ", ".join(fonts) + " -->", page, count=1, flags=re.I)
    # The stage fills the frame of the film and is its composition.
    page = page.replace("#stage{position:absolute;left:50%;top:50%;", "#stage{position:relative;", 1)
    page, stages = re.subn(r'<div id="stage"', '<div id="stage" data-composition-id="main" data-start="0" data-duration="SECONDS" data-width="1920" data-height="1080"', page, count=1)
    page = re.sub(r"function fit\(\)\{.*?\(\$\{s\}\)`;\}", "function fit(){}", page, count=1)
    seconds = re.search(r"\bDUR\s*=\s*([\d.]+)", page)
    controls = re.search(r"/\* -+ kontrol.*?(?=\n</script>)", page, re.S)
    if not (stages and seconds and controls):
        raise SystemExit("A starter of bang-motion is not built as expected.")
    ending = """/* The engine asks for a moment, and the world is drawn for it. */
tl.pause(0);
addEventListener('hf-seek',e=>{tl.time(Math.min(e.detail.time,DUR),false);applyCam();});
document.fonts.ready.then(()=>applyCam());
window.__timelines=window.__timelines||{};
window.__timelines.main=tl;"""
    if "function applyCam" not in page and "applyCam=" not in page:
        ending = ending.replace("applyCam();", "").replace("document.fonts.ready.then(()=>applyCam());\n", "")
    return (page[:controls.start()] + ending + page[controls.end():]).replace("SECONDS", seconds.group(1), 1)


def manim(folder):
    skill = SOURCES / "video-use/skills/manim-video"
    copy(skill, folder, "references")
    return "", (skill / "SKILL.md").read_text()


def nano(folder):
    copy(SOURCES / "nanolize/nano-code2video/skill", folder, "references/python2d.md", "references/cpp.md", "references/threejs.md")
    return "", ""


def ffmpeg(folder):
    return "", (SOURCES / "ffmpeg/skills/ffmpeg-skill/SKILL.md").read_text()


def lemo(folder):
    import json

    lines = []
    for style in sorted((SOURCES / "lemo/styles").glob("*/STYLE.md")):
        name = style.parent.name
        about = json.loads((style.parent / "style.json").read_text()) if (style.parent / "style.json").is_file() else None
        if about is None:
            continue
        lines.append(f"- {name}: {about['en']} ({about['category_en']}). Good for {', '.join(about.get('uses', [])).lower()}.")
        (folder / "styles").mkdir(parents=True, exist_ok=True)
        shutil.copy2(style, folder / "styles" / f"{name}.md")
    (folder / "styles/INDEX.md").write_text("# The looks\n\n" + "\n".join(lines) + "\n")
    return "", ""


def onetake(folder):
    source = SOURCES / "onetake"
    copy(source, folder, "references/rhythm.md", "references/composition.md", "references/motion-library.md")
    (folder / "assets").mkdir()
    shutil.copy2(source / "lib/motion.js", folder / "assets/motion.js")
    return "", ""


MAKERS = {"huashu": huashu, "anidoodle": anidoodle, "papercraft": papercraft, "bang": bang, "manim": manim, "nano": nano, "ffmpeg": ffmpeg, "lemo": lemo, "onetake": onetake}


def main():
    made = 0
    for page in sorted((HERE / "skills").glob("*.md")):
        head, here = parts(page.read_text())
        about = dict(line.split(": ", 1) for line in head.splitlines())
        maker, *guide = about["from"].split()
        folder = SHELF / f".new-{page.stem}"
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir(parents=True)
        before, original = hyperframes(folder, *guide) if maker == "hyperframes" else MAKERS[maker](folder)
        head = [f"name: {about['name']}", f"description: {about['description']}", f"source: {about['source']}"] + (["named-only: true"] if "named" in about else [])
        text = "---\n" + "\n".join(head) + "\n---\n\n" + before + here.strip()
        if original:
            text = text.rstrip() + ("\n\n---\n\n" if here.strip() else "") + parts(original)[1].strip()
        (folder / "SKILL.md").write_text(text.strip() + "\n")
        (folder / "ABOUT").write_text(about["about"] + "\n")
        source = SOURCES / (maker if maker not in ("manim", "nano") else {"manim": "video-use", "nano": "nanolize"}[maker])
        for name in ("LICENSE", "LICENSE.md", "NOTICE"):
            if (source / name).is_file():
                shutil.copy2(source / name, folder / name)
        shutil.rmtree(SHELF / page.stem, ignore_errors=True)
        folder.rename(SHELF / page.stem)
        made += 1
    print(f"{made} skills")


main()
