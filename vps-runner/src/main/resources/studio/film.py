#!/usr/bin/env python3
"""The film studio: one command for everything that a film made of code needs. It works in the folder of the film.

  film check                      everything that is wrong with index.html, in a few lines
  film shots [t ...] [-o FILE]    one picture with frames of the film; without times, the ones that tell most
  film render [--draft]           the finished MP4, with levelled sound and a poster
  film say "TEXT" [-o NAME] [--voice V] [--lang tr] [--speed 1.0]    a narrator, with the time of every word
  film voices                     who can speak
  film music [WORDS]              the tracks; film music use ID [--seconds N] [--start S]  cuts one to length, with its beats
  film sfx [use NAME ...]         the sound effects
  film join FILE ... -o NAME [--cuts 3,5]   clips one after the other as one: NAME.mp4 with its sound in NAME.mp3
  film manim FILE.py SCENE ...    scenes of a Manim file (mathematics, diagrams) as clips for the film
  film doodle scaffold|still|render NAME ...    clips drawn by the engine of anidoodle (its skill tells how)
  film python FILE.py ...         a script with numpy, scipy, Pillow and cairo, for pictures that are computed
  film font "NAME" [WEIGHT ...]   brings a font of Google Fonts into the film
  film blocks WORDS               ready-made parts: transitions, charts, maps, captions, devices; film add NAME puts one in
  film skill [WORDS]              instructions for special kinds of films; film skill get NAME puts one in this folder
"""

import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

TOOLS = Path(os.environ.get("STUDIO") or Path(__file__).resolve().parent.parent)
ENGINE = TOOLS / "hyperframes"
OUT = Path(".tessera/tmp/film")
WISH = OUT / "wish.json"
MAIN = Path("index.html")

# Findings that are about the engine's own editor or that a film may well have on purpose.
NOISE = {
    "nested_structure_needs_subcomposition", "audio_none", "timeline_track_too_dense", "composition_file_too_large", "font_face_local_only",
    "composition_self_attribute_selector", "missing_composition_variables", "standalone_composition_wrapped_in_template",
}
MAX_FINDINGS = 14
SHEET_FRAMES = 9
SHEET_WIDTH = 1500
LOUDNESS = -14


def fail(message, code=1):
    print(message)
    sys.exit(code)


def run(args, **more):
    return subprocess.run([str(a) for a in args], capture_output=True, text=True, errors="replace", **more)


def words_of(args):
    return [w for w in re.split(r"[^\w]+", " ".join(args).lower()) if w]


def option(args, name, default=None):
    """Takes `name value` out of [args]."""
    if name not in args:
        return default
    at = args.index(name)
    if at + 1 >= len(args):
        fail(f"{name} needs a value")
    value = args[at + 1]
    del args[at:at + 2]
    return value


def wish():
    try:
        return json.loads(WISH.read_text())
    except (OSError, ValueError):
        return {}


# ------------------------------------------------------------------ engine


def browser():
    given = os.environ.get("HYPERFRAMES_BROWSER_PATH")
    if given:
        return given
    homes = [os.environ.get("PLAYWRIGHT_BROWSERS_PATH"), "/opt/pw-browsers", str(Path.home() / ".cache/ms-playwright"), "/root/.cache/ms-playwright"]
    names = ("chrome-headless-shell", "headless_shell")
    found = [p for home in homes if home for name in names for p in Path(home).glob(f"chromium_headless_shell-*/*/{name}") if p.is_file()]
    return str(max(found, key=lambda p: [int(n) for n in re.findall(r"\d+", str(p))] or [0])) if found else ""


def engine_environment():
    home = ENGINE / "home"
    home.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, HOME=str(home), HYPERFRAMES_NO_TELEMETRY="1", DO_NOT_TRACK="1", HF_CLI_TELEMETRY_DISABLED="1",
               HYPERFRAMES_NO_UPDATE_CHECK="1", HYPERFRAMES_SKIP_UPDATE_CHECK="1", HYPERFRAMES_NO_AUTO_INSTALL="1", HYPERFRAMES_NO_OPTIONAL_INSTALL="1")
    # Of itself the engine gives a film of more than 1000 frames one worker on four cores. Two make a film of a minute in 70 s
    # instead of 126 s, and a scene that is costly to draw still gets one.
    env.setdefault("PRODUCER_CORES_PER_WORKER", "2")
    own_node = ENGINE / "node/bin"
    if own_node.is_dir():
        env["PATH"] = f"{own_node}{os.pathsep}{env.get('PATH', '')}"
    chrome = browser()
    if chrome:
        env["HYPERFRAMES_BROWSER_PATH"] = chrome
    return env


def engine(*args, progress=None, limit=1500):
    """Runs the film engine. [progress] gets every line that it writes while it works."""
    command = ["node", str(ENGINE / "node_modules/hyperframes/dist/cli.js"), *map(str, args)]
    if not Path(command[1]).is_file():
        fail("The film engine is not installed on this machine.", 3)
    env = engine_environment()
    err = OUT / "engine.log"
    OUT.mkdir(parents=True, exist_ok=True)
    with err.open("w") as log:
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=log, text=True, errors="replace", env=env)
        chunks = []
        started = time.time()
        if progress is None:
            try:
                out, _ = process.communicate(timeout=limit)
            except subprocess.TimeoutExpired:
                process.kill()
                fail(f"The engine did not answer within {limit} seconds.")
            chunks.append(out)
        else:
            for line in process.stdout:
                chunks.append(line)
                progress(line)
                if time.time() - started > limit:
                    process.kill()
                    fail(f"The film was not ready after {limit} seconds. Make it shorter or simpler.")
            process.wait()
    return process.returncode, "".join(chunks), err.read_text(errors="replace")


def last_lines(text, count=12):
    text = re.sub(r"\x1b\[[0-9;?]*[A-Za-z]", "", text)
    lines = [line.strip() for line in re.split(r"[\r\n]+", text) if line.strip()]
    return "\n".join(line[:300] for line in lines[-count:])


# ------------------------------------------------------------------ what the film says about itself


def root_of(html):
    for tag in re.findall(r"<[a-zA-Z][^>]*\bdata-composition-id\s*=[^>]*>", html):
        if "data-composition-src" not in tag:
            return tag
    return ""


def attribute(tag, name):
    found = re.search(rf"\b{re.escape(name)}\s*=\s*[\"']([^\"']*)[\"']", tag)
    return found.group(1).strip() if found else ""


def number(text):
    try:
        return float(text)
    except ValueError:
        return 0.0


def shape():
    html = MAIN.read_text(errors="replace")
    root = root_of(html)
    title = re.search(r"<title>(.*?)</title>", html, re.S | re.I)
    return {
        "width": int(number(attribute(root, "data-width"))), "height": int(number(attribute(root, "data-height"))),
        "seconds": number(attribute(root, "data-duration")), "title": re.sub(r"\s+", " ", title.group(1)).strip()[:80] if title else "",
    }


def sources():
    """The files that make up the film."""
    return [MAIN] + sorted(Path("compositions").rglob("*.html") if Path("compositions").is_dir() else [])


def own_findings():
    """What the engine cannot know: the wish of the user, and files that are not there."""
    want, is_, found = wish(), shape(), []
    if not is_["seconds"]:
        found.append("index.html: the root needs data-composition-id, data-duration, data-width and data-height.")
    if want.get("width") and is_["width"] and (is_["width"], is_["height"]) != (want["width"], want["height"]):
        found.append(f"index.html: the user wants {want['width']}x{want['height']}, the root says {is_['width']}x{is_['height']}. Change data-width, data-height and the layout.")
    asked = want.get("seconds") or 0
    if asked and is_["seconds"] and abs(is_["seconds"] - asked) > max(1.5, asked * 0.15):
        found.append(f"index.html: the user wants about {asked} seconds, the film has {is_['seconds']:g}.")
    if not is_["title"]:
        found.append("index.html: give the film a name in <title>, in the user's language.")
    sounds, missing = 0, set()
    for path in sources():
        html = path.read_text(errors="replace")
        html = re.sub(r"<!--.*?-->", "", html, flags=re.S)
        sounds += len(re.findall(r"<audio\b[^>]*\bsrc\s*=", html)) + len(re.findall(r"<video\b[^>]*data-has-audio", html))
        for src in re.findall(r"<(?:audio|video|img|source|script|image)\b[^>]*?\b(?:src|href)\s*=\s*[\"']([^\"'#?]+)", html):
            if re.match(r"(?:[a-z]+:|//|data:|\$\{)", src):
                continue
            if not any((base / src).is_file() for base in (Path("."), path.parent)):
                missing.add(f"{path}: {src} does not exist.")
        for src in re.findall(r"<(?:audio|video|img|source|script)\b[^>]*?\bsrc\s*=\s*[\"'](https?:[^\"']+)", html):
            missing.add(f"{path}: {src[:120]} comes from the internet. Download it into assets/ (scripts are in vendor/), so the film renders the same every time.")
    found += sorted(missing)
    if want.get("sound") in ("music", "voice") and not sounds:
        found.append("The user wants sound, and the film has none. " + ("Use `film say` for the narrator and `film music` under it." if want["sound"] == "voice" else "Use `film music` and `film sfx`."))
    if want.get("sound") == "none" and sounds:
        found.append("The user wants a silent film. Take the sound out.")
    return found


def check(args):
    if not MAIN.is_file():
        fail("ERROR There is no index.html in this folder yet. It is the film.")
    errors, notes = [f"ERROR {line}" for line in own_findings()], []
    code, out, err = engine("check", "--json", limit=240)
    try:
        report = json.loads(out[out.index("{"):])
    except ValueError:
        fail("\n".join(errors + ["ERROR The engine could not open the film:", last_lines(err or out)]))
    seen = set()
    for part in ("lint", "runtime", "layout", "motion", "contrast", "craft", "audio"):
        for f in (report.get(part) or {}).get("findings") or []:
            name = f.get("code") or part
            place = Path(str(f.get("sourceFile") or f.get("file") or "index.html")).name
            line = f"{place}:{f['line']}" if f.get("line") else place
            at = f" at {f['time']:g}s" if isinstance(f.get("time"), (int, float)) and f["time"] else ""
            key = (name, f.get("selector"), str(f.get("message"))[:80])
            if name in NOISE or key in seen or f.get("severity") == "info":
                continue
            seen.add(key)
            hint = f" → {f['fixHint']}" if f.get("fixHint") else ""
            selector = f" {f['selector']}" if f.get("selector") and str(f["selector"]) not in str(f.get("message")) else ""
            text = re.sub(r"\s+", " ", f"{line}{at}{selector} [{name}] {f.get('message', '')}{hint}")[:420]
            (errors if f.get("severity") == "error" else notes).append(("ERROR " if f.get("severity") == "error" else "note  ") + text)
    is_ = shape()
    shown = errors[:MAX_FINDINGS] + notes[: max(0, MAX_FINDINGS - len(errors))]
    left = len(errors) + len(notes) - len(shown)
    print("\n".join(shown + ([f"… and {left} more"] if left > 0 else [])))
    summary = f"{is_['width']}x{is_['height']}, {is_['seconds']:g} s, {len(errors)} errors, {len(notes)} notes"
    if errors:
        fail(f"FAILED: {summary}")
    print(f"OK: {summary}")


# ------------------------------------------------------------------ pictures


def telling_times(seconds):
    """Late in every scene, where it is complete, and evenly over what is left."""
    starts = set()
    html = MAIN.read_text(errors="replace")
    for tag in re.findall(r"<(?!audio)[a-zA-Z][^>]*\bdata-start\s*=[^>]*>", html):
        start, length = number(attribute(tag, "data-start")), number(attribute(tag, "data-duration"))
        if length and length < seconds * 0.8:
            starts.add(round(min(start + length * 0.62, seconds - 0.1), 2))
    even = [round(seconds * (i + 0.5) / SHEET_FRAMES, 2) for i in range(SHEET_FRAMES)]
    chosen = sorted(starts)
    if len(chosen) > SHEET_FRAMES - 1:
        step = len(chosen) / (SHEET_FRAMES - 1)
        chosen = [chosen[int(i * step)] for i in range(SHEET_FRAMES - 1)]
    gap = seconds / SHEET_FRAMES * 0.45
    for t in even:
        if len(chosen) < SHEET_FRAMES - 1 and all(abs(t - c) > gap for c in chosen):
            chosen.append(t)
    return sorted(set(chosen + [round(max(0.0, seconds - 0.15), 2)]))


def shots(args):
    if not MAIN.is_file():
        fail("There is no index.html in this folder yet.")
    target = Path(option(args, "-o") or OUT / "sheet.jpg")
    seconds = shape()["seconds"] or 1
    times = [min(max(number(a.rstrip("s")), 0.0), seconds - 0.03) for a in args] or telling_times(seconds)
    times = sorted(set(round(t, 2) for t in times))[:16]
    code, out, err = engine("snapshot", "--at", ",".join(f"{t:g}" for t in times), limit=240)
    frames = [Path(p) for p in re.findall(r"(/\S+/frame-[^\s]+\.png)", re.sub(r"\x1b\[[0-9;?]*[A-Za-z]", "", out + "\n" + err))]
    # The engine adds the end of the film to what was asked for.
    frames = [p for p in dict.fromkeys(frames) if p.is_file()][:len(times)]
    if code != 0 or not frames:
        fail("No frame came out:\n" + last_lines(err + "\n" + out))
    sheet(frames, times, target)
    shutil.rmtree(frames[0].parent, ignore_errors=True)
    print(f"{target}: the film at {', '.join(f'{t:g}s' for t in times[:len(frames)])}. Look at it with read_file.")


def sheet(frames, times, target):
    """One picture of all [frames], from left to right and top to bottom, each with its time."""
    is_ = shape()
    ratio = (is_["width"] or 16) / (is_["height"] or 9)
    columns = 1 if len(frames) == 1 else (2 if len(frames) == 2 else (3 if ratio >= 1 else min(5, len(frames))))
    width = SHEET_WIDTH // columns // 2 * 2
    filters = []
    for i, _ in enumerate(frames):
        label = f"{times[i]:g}s" if i < len(times) else ""
        filters.append(f"[{i}:v]scale={width}:-2,drawtext=text='{label}':x=10:y=8:fontsize={max(18, width // 24)}:fontcolor=white:box=1:boxcolor=black@0.65:boxborderw=6,setsar=1[f{i}]")
    height = int(width / ratio) // 2 * 2
    places = "|".join(f"{(i % columns) * (width + 6)}_{(i // columns) * (height + 6)}" for i in range(len(frames)))
    joined = "".join(f"[f{i}]" for i in range(len(frames)))
    graph = ";".join(filters) + (f";{joined}xstack=inputs={len(frames)}:layout={places}:fill=gray[out]" if len(frames) > 1 else ";[f0]null[out]")
    target.parent.mkdir(parents=True, exist_ok=True)
    made = run(["ffmpeg", "-y", "-v", "error", *[a for f in frames for a in ("-i", f)], "-filter_complex", graph, "-map", "[out]", "-frames:v", "1", "-q:v", "3", target])
    if made.returncode != 0:
        fail("The frames could not be put together: " + last_lines(made.stderr, 4))


# ------------------------------------------------------------------ clips of real footage


def lastframe(args):
    """For the runner: the picture that the next clip of a scene begins with."""
    target = Path(option(args, "-o", "last.png"))
    if not args or not Path(args[0]).is_file():
        fail("film lastframe CLIP -o PICTURE")
    target.parent.mkdir(parents=True, exist_ok=True)
    # Seeking to the very end finds nothing, so the last half second is decoded and each frame replaces the one before.
    made = run(["ffmpeg", "-y", "-v", "error", "-sseof", "-0.5", "-i", args[0], "-an", "-update", "1", target])
    if made.returncode != 0 or not target.is_file():
        fail("There is no last frame: " + last_lines(made.stderr, 4))


def clip_facts(path):
    out = run(["ffprobe", "-v", "error", "-show_entries", "stream=codec_type,width,height,r_frame_rate,duration:format=duration", "-of", "json", path]).stdout
    data = json.loads(out or "{}")
    streams = data.get("streams") or []
    video = next((s for s in streams if s.get("codec_type") == "video"), None)
    if video is None:
        fail(f"{path} is no video.")
    above, _, below = str(video.get("r_frame_rate") or "24/1").partition("/")
    rate = number(above) / (number(below or "1") or 1)
    seconds = number(str(video.get("duration") or (data.get("format") or {}).get("duration") or 0))
    return {"width": video["width"], "height": video["height"], "rate": rate if 1 <= rate <= 120 else 24, "seconds": seconds, "sound": any(s.get("codec_type") == "audio" for s in streams)}


def join(args):
    target = option(args, "-o")
    cuts = {int(number(c)) for c in (option(args, "--cuts") or "").split(",") if c.strip()}
    if not args or not target:
        fail('film join CLIP CLIP ... -o assets/footage/NAME. A clip begins with the last frame of the one before; name those that do not with --cuts 3,5.')
    for path in args:
        if not Path(path).is_file():
            fail(f"There is no {path}.")
    target = Path(target).with_suffix("")
    target.parent.mkdir(parents=True, exist_ok=True)
    facts = [clip_facts(p) for p in args]
    width, height, rate = facts[0]["width"] // 2 * 2, facts[0]["height"] // 2 * 2, min(facts[0]["rate"], 60)
    graph, starts, at = [], [], 0.0
    for i, clip in enumerate(facts):
        # The frame that two clips share would stand still for a moment if both showed it.
        skip = 1 / clip["rate"] if i > 0 and i + 1 not in cuts else 0
        length = max(clip["seconds"] - skip, 0.1)
        starts.append(round(at, 2))
        at += length
        graph.append(
            f"[{i}:v]trim=start={skip / 2 if skip else 0:.5f},setpts=PTS-STARTPTS,scale={width}:{height}:force_original_aspect_ratio=increase,crop={width}:{height},setsar=1,fps={rate:.5f},format=yuv420p[v{i}]")
        sound = f"[{i}:a]atrim=start={skip:.5f},asetpts=PTS-STARTPTS,aresample=48000,aformat=channel_layouts=stereo" if clip["sound"] else "anullsrc=r=48000:cl=stereo"
        fade = min(0.04, length / 4)
        graph.append(f"{sound},apad,atrim=duration={length:.5f},afade=t=in:d={fade:.3f},afade=t=out:st={length - fade:.3f}:d={fade:.3f}[a{i}]")
    graph.append("".join(f"[v{i}][a{i}]" for i in range(len(facts))) + f"concat=n={len(facts)}:v=1:a=1[v][a]")
    video, sound = target.with_suffix(".mp4"), target.with_suffix(".mp3")
    # Tessera keeps no file of 100 MB or more with a version of the film.
    most = min(12000, int(700000 / at))
    made = run(["ffmpeg", "-y", "-v", "error", *[a for p in args for a in ("-i", p)], "-filter_complex", ";".join(graph),
                "-map", "[v]", "-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-maxrate", f"{most}k", "-bufsize", f"{2 * most}k", "-g", str(round(rate)), "-movflags", "+faststart", video,
                "-map", "[a]", "-c:a", "libmp3lame", "-q:a", "3", sound])
    if made.returncode != 0:
        fail("The clips could not be joined: " + last_lines(made.stderr, 6))
    whole = clip_facts(video)
    shots = ", ".join(f"{i + 1} at {s:g}{' (cut)' if i and i + 1 in cuts else ''}" for i, s in enumerate(starts))
    print(f"{video}: {width}x{height}, {rate:.4g} fps, {whole['seconds']:.2f} s. Shots: {shots}. Their own sound: {sound}")


# ------------------------------------------------------------------ the finished film


def probe(path):
    out = run(["ffprobe", "-v", "error", "-show_entries", "stream=codec_type,width,height:format=duration,size", "-of", "json", path]).stdout
    data = json.loads(out or "{}")
    streams = data.get("streams") or []
    video = next((s for s in streams if s.get("codec_type") == "video"), {})
    return {
        "width": video.get("width", 0), "height": video.get("height", 0), "hasSound": any(s.get("codec_type") == "audio" for s in streams),
        "seconds": round(number(str((data.get("format") or {}).get("duration", 0))), 2), "bytes": int(number(str((data.get("format") or {}).get("size", 0)))),
    }


def render(args):
    is_draft = "--draft" in args
    if not MAIN.is_file():
        fail("There is no index.html in this folder yet.")
    want, is_ = wish(), shape()
    OUT.mkdir(parents=True, exist_ok=True)
    raw, final, poster, progress_file = OUT / "raw.mp4", OUT / "film.mp4", OUT / "poster.jpg", OUT / "progress"
    for old in (raw, final, poster, OUT / "film.json"):
        old.unlink(missing_ok=True)
    progress_file.write_text("0")
    shown = [0]

    def note(line):
        percents = re.findall(r"(\d{1,3})(?:\.\d+)?\s*%", line)
        if percents and shown[0] < int(percents[-1]) <= 100:
            shown[0] = int(percents[-1])
            progress_file.write_text(str(shown[0]))

    started = time.time()
    code, out, err = engine("render", "-o", raw, "-f", want.get("fps") or 30, "-q", "draft" if is_draft else "looks", progress=note)
    if code != 0 or not raw.is_file():
        fail("The film could not be rendered:\n" + last_lines(err + "\n" + out))
    made = probe(raw)
    if made["seconds"] + 0.5 < is_["seconds"]:
        fail(f"The film came out {made['seconds']:g} s long instead of {is_['seconds']:g} s.")
    level = ["-af", f"loudnorm=I={LOUDNESS}:TP=-1.5:LRA=11", "-ar", "48000", "-c:a", "aac", "-b:a", "192k"] if made["hasSound"] else ["-an"]
    if run(["ffmpeg", "-y", "-v", "error", "-i", raw, "-c:v", "copy", *level, "-movflags", "+faststart", final]).returncode != 0:
        raw.replace(final)
    raw.unlink(missing_ok=True)
    make_poster(final, made["seconds"], poster)
    made = dict(probe(final), title=is_["title"], fps=want.get("fps") or 30, renderSeconds=round(time.time() - started, 1))
    warnings = stills_in(final, made["seconds"])
    (OUT / "film.json").write_text(json.dumps(dict(made, warnings=warnings), ensure_ascii=False))
    progress_file.write_text("100")
    print(f"{final}: {made['width']}x{made['height']}, {made['seconds']:g} s, {made['bytes'] / 1e6:.1f} MB, {'with' if made['hasSound'] else 'without'} sound, rendered in {made['renderSeconds']:g} s")
    for warning in warnings:
        print("note  " + warning)


def stills_in(path, seconds):
    """Long stretches in which nothing moves or nothing is to be seen."""
    log = run(["ffmpeg", "-v", "info", "-i", path, "-an", "-vf", "scale=320:-2,freezedetect=n=0.0008:d=2.5,blackdetect=d=0.8:pix_th=0.04", "-f", "null", "-"]).stderr
    notes = [f"nothing moves for {number(d):.1f} s from {max(0.0, number(e) - number(d)):.1f}s on" for d, e in re.findall(r"freeze_duration: ([\d.]+)\s.*?freeze_end: ([\d.]+)", log, re.S)]
    notes += [f"the picture is black from {number(a):.1f}s to {number(b):.1f}s" for a, b in re.findall(r"black_start:([\d.]+) black_end:([\d.]+)", log)]
    return notes[:4]


def make_poster(path, seconds, target):
    """The frame with the most to see, which is the one that the encoder needs most bytes for."""
    best = 0
    for i in range(8):
        frame = OUT / "poster-try.jpg"
        run(["ffmpeg", "-y", "-v", "error", "-ss", f"{seconds * (0.12 + 0.1 * i):.2f}", "-i", path, "-frames:v", "1", "-vf", "scale='min(960,iw)':-2", "-q:v", "4", frame])
        if frame.is_file() and frame.stat().st_size > best:
            best = frame.stat().st_size
            frame.replace(target)
    (OUT / "poster-try.jpg").unlink(missing_ok=True)


# ------------------------------------------------------------------ sound


def voices(args=None):
    path = TOOLS / "voice/voices.json"
    if not path.is_file():
        fail("No narrator is installed on this machine.", 3)
    listed = json.loads(path.read_text())
    if args is not None:
        for v in listed:
            print(f"{v['id']}: {v['about']}")
    return listed


def refuse_unknown(args, known):
    """An option that this command does not know would otherwise be taken for a word."""
    unknown = [a for a in args if re.fullmatch(r"--?[A-Za-z][\w-]*", a)]
    if unknown:
        fail(f"There is no {unknown[0]}. The options are: {known}.")


def say(args):
    name = option(args, "-o") or option(args, "--out") or "voice"
    voice_id = option(args, "--voice")
    lang = (option(args, "--lang") or wish().get("lang") or "tr").lower()
    speed = number(option(args, "--speed") or "1") or 1.0
    source = option(args, "--file")
    refuse_unknown(args, "-o NAME, --voice V, --lang tr, --speed 1.1, --file TEXTFILE")
    text = Path(source).read_text() if source else " ".join(args)
    if not text.strip():
        fail('Say what? film say "Merhaba!" -o intro')
    listed = voices()
    voice = next((v for v in listed if v["id"] == voice_id), None) if voice_id else next((v for v in listed if lang in v["langs"]), None)
    if voice is None:
        fail(f"No narrator for {voice_id or lang}. There are: " + ", ".join(v["id"] for v in listed))
    target = Path(name) if "/" in name else Path("assets/voice") / name
    target = target.with_suffix(".mp3")
    target.parent.mkdir(parents=True, exist_ok=True)
    wav = OUT / "say.wav"
    OUT.mkdir(parents=True, exist_ok=True)
    order = {"text": text, "voice": voice, "lang": lang, "speed": speed, "wav": str(wav)}
    made = run([TOOLS / "voice/venv/bin/python", Path(__file__).resolve().parent / "speak.py"], input=json.dumps(order), env=dict(os.environ, HOME=str(TOOLS / "voice/home"), HF_HUB_OFFLINE="1"))
    if made.returncode != 0 or not wav.is_file():
        fail("The narrator failed:\n" + last_lines(made.stderr, 6))
    spoken = json.loads(made.stdout.strip().splitlines()[-1])
    run(["ffmpeg", "-y", "-v", "error", "-i", wav, "-af", "loudnorm=I=-16:TP=-1.5", "-ar", "48000", "-b:a", "160k", target])
    wav.unlink(missing_ok=True)
    target.with_suffix(".json").write_text(json.dumps(spoken, ensure_ascii=False))
    print(f"{target}: {spoken['seconds']:.2f} s, voice {voice['id']}. The times of all words are in {target.with_suffix('.json')}: words[] with text, start, end.")
    for s in spoken["sentences"]:
        print(f"  {s['start']:6.2f} – {s['end']:6.2f}  {s['text']}")


def music(args):
    home = TOOLS / "music"
    try:
        tracks = json.loads((home / "catalog.json").read_text())["tracks"]
    except (OSError, ValueError):
        tracks = []
    if args and args[0] == "learn":
        for t in tracks:
            pulse(home / t["file"], home / f"{t['id']}.beats.json")
        return
    if args and args[0] == "use":
        return use_track(home, tracks, args[1:])
    if not tracks:
        fail("No music is installed on this machine. film music use FILE takes a file of the user.", 3)
    asked = words_of(args)
    fitting = [t for t in tracks if any(w in " ".join([t["id"], t["name"], *t["mood"]]).lower() for w in asked)] or tracks
    for t in fitting:
        print(f"{t['id']}: {', '.join(t['mood'])}; {t['bpm']:g} bpm, {t['duration']:.0f} s")
    print("film music use ID --seconds N cuts one to length. It takes a file of the user as well.")


def pulse(path, kept):
    """Where the beats and bars of a piece are, how loud its parts are and where it lifts. Found once, then read from [kept]."""
    try:
        return json.loads(kept.read_text())
    except (OSError, ValueError):
        pass
    finder = TOOLS / "music/pulse/beats.js"
    if not finder.is_file():
        fail("The beats of music cannot be found on this machine.", 3)
    script = "const m = await import(process.argv[1]); const a = m.analyzeFile(process.argv[2]); console.log(JSON.stringify({bpm: a.bpm, sure: a.confidence, beats: a.beats, bars: a.downbeats, parts: a.sections, lifts: a.drops, end: a.end, duration: a.duration}))"
    found = run(["node", "--input-type=module", "-e", script, finder.resolve(), Path(path).resolve()], env=engine_environment())
    if found.returncode != 0:
        fail("The beats of this music were not found:\n" + last_lines(found.stderr, 4))
    facts = json.loads(found.stdout.strip().splitlines()[-1])
    kept.parent.mkdir(parents=True, exist_ok=True)
    kept.write_text(json.dumps(facts))
    return facts


def use_track(home, tracks, args):
    length = number(option(args, "--seconds") or "0") or (shape()["seconds"] if MAIN.is_file() else 0) or wish().get("seconds") or 30
    start = option(args, "--start")
    refuse_unknown(args, "--seconds N, --start S")
    track = next((t for t in tracks if args and t["id"] == args[0]), None)
    own = Path(args[0]) if args and not track else None
    if track is None and not (own and own.is_file()):
        fail("There is no such track. film music lists them.")
    path = own or home / track["file"]
    name = own.name if own else track["id"]
    facts = pulse(path, OUT / f"{own.stem}.beats.json" if own else home / f"{track['id']}.beats.json")
    bars = facts["bars"] or facts["beats"] or [0.0]
    end = facts["end"] or facts["duration"]
    length = min(length, end - bars[0])
    first = min(bars, key=lambda b: abs(b - number(start))) if start else best_start(facts, length, end)
    target = Path("assets/music.mp3")
    target.parent.mkdir(parents=True, exist_ok=True)
    fade = min(1.6, length / 6)
    raw = OUT / "music-cut.mp3"
    raw.parent.mkdir(parents=True, exist_ok=True)
    cut = run(["ffmpeg", "-y", "-v", "error", "-ss", f"{first:.3f}", "-t", f"{length:.3f}", "-i", path, "-vn", "-af", f"afade=t=in:d=0.02,afade=t=out:st={length - fade:.3f}:d={fade:.3f}", "-b:a", "192k", raw])
    if cut.returncode != 0:
        fail("The track could not be cut: " + last_lines(cut.stderr, 4))
    raw.replace(target)
    beats = [round(b - first, 2) for b in facts["beats"] if first - 0.02 <= b < first + length]
    downbeats = [round(b - first, 2) for b in bars if first - 0.02 <= b < first + length]
    lifts = sorted(round(s["t"] - first, 2) for s in facts["lifts"] if first < s["t"] < first + length - 1)
    target.with_suffix(".json").write_text(json.dumps({"bpm": facts["bpm"], "beats": beats, "bars": downbeats, "lifts": lifts}))
    print(f"{target}: {length:g} s of {name} from {first:.1f}s on, {facts['bpm']:g} bpm, a beat every {60 / facts['bpm']:.3f} s.")
    if facts["sure"] < 0.3:
        print("  It has no clear pulse: cut by ear, not by these beats.")
    print("  bars begin at: " + ", ".join(f"{b:g}" for b in downbeats))
    if lifts:
        print("  the music lifts at: " + ", ".join(f"{b:g}" for b in lifts) + ". Put the big moment there.")
    print("  All beats are in assets/music.json. Cut scenes on bars and land hits on beats.")


def best_start(facts, length, end):
    """The bar from which the piece grows towards its last third, where a film has its big moment."""
    bars = facts["bars"] or facts["beats"] or [0.0]
    parts = facts["parts"]

    def loudness(a, b):
        shares = [(max(0.0, min(b, p["end"]) - max(a, p["start"])), p["energy"]) for p in parts]
        time_ = sum(t for t, _ in shares)
        return sum(t * e for t, e in shares) / time_ if time_ else 0.0

    choices = [b for b in bars if b + length <= end + 0.5] or [bars[0]]
    return max(choices, key=lambda b: loudness(b + length * 0.45, b + length * 0.9) * 1.2 - loudness(b, b + length * 0.25) * 0.8 - (0.0 if b == choices[0] else 0.04))


def sfx(args):
    home = TOOLS / "sfx"
    sounds = {p.stem: p for p in sorted(home.glob("*.mp3"))}
    if not sounds:
        fail("No sound effects are installed on this machine.", 3)
    names = [a for a in args if a != "use"]
    if names:
        target = Path("assets/sfx")
        target.mkdir(parents=True, exist_ok=True)
        unknown = [a for a in names if a not in sounds]
        for name in [a for a in names if a in sounds]:
            shutil.copyfile(sounds[name], target / f"{name}.mp3")
            print(f"{target / name}.mp3: {probe(target / f'{name}.mp3')['seconds']:g} s")
        if unknown:
            fail("There is no " + ", ".join(unknown) + ". There are: " + ", ".join(sounds))
        return
    print(", ".join(f"{n} ({probe(p)['seconds']:.1f} s)" for n, p in sounds.items()))
    print("film sfx use NAME ... puts them into assets/sfx.")


# ------------------------------------------------------------------ ready-made parts and instructions


def listed_blocks():
    registry = ENGINE / "registry"
    found = []
    for path in sorted(registry.glob("*/*/registry-item.json")):
        try:
            item = json.loads(path.read_text())
        except ValueError:
            continue
        found.append((item.get("name") or path.parent.name, re.sub(r"\s+", " ", item.get("description") or item.get("title") or ""), " ".join(item.get("tags") or []), path.parent))
    return found


def ranked(asked, entries):
    """[entries] are (name, description, more words, where), best first."""
    texts = [(e, e[0].lower().replace("-", " "), e[1].lower(), str(e[2]).lower()) for e in entries]
    rare = {w: math.log(1 + len(texts) / (1 + sum(1 for t in texts if w in f"{t[1]} {t[2]} {t[3]}"))) for w in asked}

    def score(t):
        return sum(rare[w] * (3 * (w in t[1]) + 1.5 * (w in t[3]) + (w in t[2])) for w in asked)

    scored = sorted(((score(t), t[0]) for t in texts), key=lambda s: -s[0])
    return [e for s, e in scored if s > 0]


def blocks(args):
    entries = listed_blocks()
    if not entries:
        fail("No ready-made parts are installed on this machine.", 3)
    found = ranked(words_of(args), entries) if args else []
    if not found:
        kinds = sorted({w for e in entries for w in str(e[2]).split()})
        print(f"{len(entries)} parts. Search in English, for example: film blocks chart bar. Words that they have: " + ", ".join(kinds[:60]))
        return
    for name, about, _, _ in found[:8]:
        print(f"{name}: {about[:220]}")
    print("film add NAME puts one into this film.")


def add(args):
    if not args:
        fail("Add what? film blocks WORDS finds the names.")
    entry = next((e for e in listed_blocks() if e[0] == args[0]), None)
    if entry is None:
        fail(f"There is no part {args[0]}. film blocks WORDS finds the names.")
    code, out, err = engine("add", args[0], "--json", limit=90)
    if code != 0:
        fail("It could not be added:\n" + last_lines(err + "\n" + out))
    print(last_lines(out, 30))


def manim(args):
    """Mathematics that moves, as a clip in the shape of the film."""
    program = TOOLS / "manim/bin/manim"
    if not program.is_file():
        fail("Manim is not installed on this machine.", 3)
    refuse_unknown(args, "FILE.py SCENE ...")
    if len(args) < 2 or not Path(args[0]).is_file():
        fail("film manim FILE.py SCENE ... renders scenes of a Manim file into assets/manim/SCENE.mp4")
    is_ = shape() if MAIN.is_file() else {}
    width, height, fps = is_.get("width") or 1920, is_.get("height") or 1080, wish().get("fps") or 30
    media = (OUT / "manim").resolve()
    tex = TOOLS / "tex/bin/x86_64-linux"
    env = dict(os.environ, PATH=f"{tex}{os.pathsep}{os.environ.get('PATH', '')}")
    made = run([program, "render", "--resolution", f"{width},{height}", "--fps", str(fps), "--media_dir", media, "--progress_bar", "none", "-v", "WARNING", args[0], *args[1:]], env=env)
    clips = {p.stem: p for p in media.glob("videos/**/*.mp4") if "partial_movie_files" not in p.parts}
    target = Path("assets/manim")
    target.mkdir(parents=True, exist_ok=True)
    missing = [scene for scene in args[1:] if scene not in clips]
    if made.returncode != 0 or missing:
        fail("Manim failed" + (f" ({', '.join(missing)})" if missing else "") + ":\n" + last_lines(made.stderr + "\n" + made.stdout, 14))
    for scene in args[1:]:
        shutil.copyfile(clips[scene], target / f"{scene}.mp4")
        print(f"{target / scene}.mp4: {probe(target / f'{scene}.mp4')['seconds']:g} s")


def python(args):
    """Runs a script of the film with the libraries that Manim brings along."""
    program = TOOLS / "manim/bin/python"
    if not program.is_file():
        fail("Python for films is not installed on this machine.", 3)
    if not args:
        fail("film python FILE.py ... runs a script with numpy, scipy, Pillow and cairo")
    sys.stdout.flush()
    sys.exit(subprocess.run([str(program), *args]).returncode)


DOODLES = ("scaffold", "still", "render", "gate")


def doodle(args):
    """The drawing engine of anidoodle works in doodle/, beside the film that shows its clips."""
    engine_home = TOOLS / "doodle"
    if not (engine_home / "node_modules").is_dir():
        fail("The drawing engine is not installed on this machine.", 3)
    if len(args) < 2 or args[0] not in DOODLES:
        fail("film doodle scaffold NAME --format 16x9 --duration 12, then film doodle still NAME --frame 40 --out out/look.png, then film doodle render NAME")
    task, name, more = args[0], args[1], args[2:]
    home = Path("doodle")
    env = engine_environment()
    chrome = browser()
    if "chromium_headless_shell-" in chrome:
        env["PLAYWRIGHT_BROWSERS_PATH"] = chrome.split("/chromium_headless_shell-")[0]
    if task == "scaffold":
        made = run(["node", engine_home / "tools/scaffold.mjs", home, "--film", name, *more], env=env)
    elif not home.is_dir():
        fail(f"film doodle scaffold {name} comes first.")
    else:
        made = None
    if home.is_dir():
        libraries = home / "node_modules"
        if not libraries.exists():
            libraries.unlink(missing_ok=True)
            libraries.symlink_to(engine_home / "node_modules")
        if ".gitignore" not in [p.name for p in home.iterdir()]:
            (home / ".gitignore").write_text("node_modules\nout\n")
    if made is None:
        if task == "render" and "--out" not in more:
            Path("assets/doodle").mkdir(parents=True, exist_ok=True)
            more = [*more, "--out", str(Path(f"assets/doodle/{name}.mp4").resolve())]
        made = run(["node", f"tools/{task}.mjs", name, *more], env=env, cwd=home)
    print(last_lines(made.stdout + "\n" + made.stderr, 14))
    if made.returncode == 0 and task == "scaffold":
        print(f"The scene is in {home}/src/films/. " + ", ".join(sorted(str(p) for p in home.glob(f"src/films/**/*{name}*"))[:4]))
    sys.exit(made.returncode)


FONTS = "https://api.fontsource.org/v1/fonts/"
FONT_FILES = "https://cdn.jsdelivr.net/fontsource/fonts/"


def font(args):
    """A font of Google Fonts as files of the film, with the letters of all languages that use the Latin alphabet."""
    import urllib.error
    import urllib.request

    def fetched(address):
        with urllib.request.urlopen(urllib.request.Request(address, headers={"User-Agent": "film-studio"}), timeout=30) as answer:
            return answer.read()

    weights = [a for a in args if a.isdigit()]
    family = " ".join(a for a in args if not a.isdigit()).strip()
    key = re.sub(r"[^a-z0-9]+", "-", family.lower()).strip("-")
    if not key:
        fail('film font "NAME" [WEIGHT ...], for example film font "Caveat" 700')
    try:
        about = json.loads(fetched(FONTS + key))
    except (OSError, ValueError) as error:
        gone = isinstance(error, urllib.error.HTTPError) and error.code == 404
        fail(f"Google Fonts has no font named {family}." if gone else f"The font could not be fetched: {error}")
    there = [str(w) for w in about["weights"]]
    chosen = [w for w in weights if w in there] or [w for w in ("400", "700") if w in there] or there[:1]
    subsets = [x for x in ("latin", "latin-ext", "cyrillic", "greek", "arabic") if x in about["subsets"]] or [about["defSubset"]]
    home = Path("assets/fonts")
    home.mkdir(parents=True, exist_ok=True)
    rules = []
    for weight in chosen:
        for subset in subsets:
            name = f"{key}-{subset}-{weight}.woff2"
            try:
                (home / name).write_bytes(fetched(f"{FONT_FILES}{key}@latest/{subset}-{weight}-normal.woff2"))
            except OSError as error:
                fail(f"The font could not be fetched: {error}")
            reach = about.get("unicodeRange", {}).get(subset)
            rules.append(f'@font-face {{ font-family: "{about["family"]}"; font-weight: {weight}; src: url("{name}") format("woff2");' + (f" unicode-range: {reach};" if reach else "") + " }")
    sheet = home / f"{key}.css"
    sheet.write_text("\n".join(rules) + "\n")
    print(f'<link rel="stylesheet" href="{sheet}"> in the head of the film, then font-family: "{about["family"]}", weight {" or ".join(chosen)} (there are {", ".join(there)}). Licence {about.get("license", "unknown")}.')


def skill_homes():
    shelf = TOOLS.parent / "skills"
    found = []
    for path in sorted(shelf.glob("*/SKILL.md")):
        head = path.read_text(errors="replace")[:6000]
        about = re.search(r"^description:\s*(?:[>|]-?\s*\n)?(.+?)(?=^\S[\w-]*:|^---)", head, re.S | re.M)
        found.append((path.parent.name, re.sub(r"\s+", " ", about.group(1)).strip().strip("\"'") if about else "", "", path.parent))
    return found


def skill(args):
    entries = skill_homes()
    if args and args[0] == "get":
        entry = next((e for e in entries if args[1:] and e[0] == args[1]), None)
        if entry is None:
            fail("There is no such skill. film skill lists them.")
        target = Path(".tessera/tmp/skills") / entry[0]
        shutil.copytree(entry[3], target, dirs_exist_ok=True, ignore=shutil.ignore_patterns("ABOUT"))
        print(f"{target}/SKILL.md: read it with read_file. What belongs to it stands beside it.")
        return
    found = (ranked(words_of(args), entries) if args else entries) or entries
    for name, about, _, _ in found[:20]:
        print(f"{name}: {about[:240]}")
    print("film skill get NAME puts one into this folder.")


COMMANDS = {"check": check, "shots": shots, "render": render, "say": say, "voices": voices, "music": music, "sfx": sfx, "blocks": blocks, "add": add, "manim": manim, "doodle": doodle, "python": python, "font": font, "skill": skill, "join": join, "lastframe": lastframe}


def main():
    args = sys.argv[1:]
    if not args or args[0] in ("-h", "--help", "help") or args[0] not in COMMANDS:
        print(__doc__.strip())
        sys.exit(0 if not args or args[0] in ("-h", "--help", "help") else 2)
    COMMANDS[args[0]](args[1:])


if __name__ == "__main__":
    main()
