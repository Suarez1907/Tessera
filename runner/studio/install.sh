#!/usr/bin/env bash
# Fills the film studio of a runner: everything that `film` (vps-runner/src/main/resources/studio) calls.
#   install.sh [HOME_OF_THE_STUDIO] [part ...]     parts: engine start voice music manim tex doodle skills; without any, all of them
# It needs ffmpeg, git, curl, uv and a headless Chromium of Playwright. Every version is fixed, and a part that is there is done again only when it is named.
set -euo pipefail

STUDIO=${1:-/opt/workspaces/tool-endpoints/studio}
shift || true
PARTS=("$@")
[ ${#PARTS[@]} -gt 0 ] || PARTS=(engine start voice music manim tex doodle skills)
TOOLS=$STUDIO/tools
HERE=$(cd "$(dirname "$0")" && pwd)

NODE=22.24.0
HYPERFRAMES=0.10.75
HYPERFRAMES_COMMIT=392cfa1f6d150d3f35f7a774ed763e73b2c5b2dc
GSAP=3.15.1
THREE=0.188.0
TORCH=2.16.0
TINYTEX=2026.12.04
HUASHU_COMMIT=eae3d7ff7195b03eba2c386e9c5f163696abc28e
ANIDOODLE_COMMIT=4c782c89199ed27ab6394b9b1a744eb61e9fc159
MUSIC=https://github.com/alchaincyf/huashu-motion/releases/download/music-v1

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$TOOLS/bin" "$STUDIO/start/vendor" "$STUDIO/skills" "$STUDIO/films"

# The files [paths] of a GitHub repository at one commit, without its history.
checkout() { # owner/name commit target paths...
  local repo=$1 commit=$2 target=$3
  shift 3
  git init -q "$target"
  git -C "$target" remote add origin "https://github.com/$repo.git"
  git -C "$target" config core.sparseCheckout true
  git -C "$target" sparse-checkout set --no-cone "$@"
  git -C "$target" fetch -q --depth 1 --filter=blob:none origin "$commit"
  git -C "$target" checkout -q FETCH_HEAD
}

# What the app shows of a tool, in the language of its user.
about() { echo "$2" > "$TOOLS/$1/ABOUT"; }

engine() {
  local home=$TOOLS/hyperframes
  mkdir -p "$home/home"
  curl -fsSL "https://nodejs.org/dist/v$NODE/node-v$NODE-linux-x64.tar.xz" -o "$WORK/node.tar.xz"
  curl -fsSL "https://nodejs.org/dist/v$NODE/SHASUMS256.txt" | grep " node-v$NODE-linux-x64.tar.xz\$" | sed "s| .*|  $WORK/node.tar.xz|" | sha256sum -c --quiet
  rm -rf "$home/node" && mkdir "$home/node"
  tar -xJf "$WORK/node.tar.xz" -C "$home/node" --strip-components=1 --exclude='*/include' --exclude='*/share' --exclude='*.md'
  echo '{"private":true}' > "$home/package.json"
  (cd "$home" && PATH=$home/node/bin:$PATH HOME=$home/home PUPPETEER_SKIP_DOWNLOAD=1 npm install --no-audit --no-fund --loglevel=error "hyperframes@$HYPERFRAMES" "gsap@$GSAP" "three@$THREE")
  checkout heygen-com/hyperframes "$HYPERFRAMES_COMMIT" "$WORK/hf" '/registry/blocks/' '/registry/components/' '/registry/registry.json' '/skills/media-use/audio/assets/sfx/'
  rm -rf "$home/registry" "$TOOLS/sfx"
  mv "$WORK/hf/registry" "$home/registry"
  mv "$WORK/hf/skills/media-use/audio/assets/sfx" "$TOOLS/sfx"
  about hyperframes "Koddan film çıkaran motor (HyperFrames, GSAP, three.js) ve $(find "$home/registry" -name registry-item.json | wc -l) hazır parça: geçiş, grafik, harita, altyazı, cihaz"
  about sfx "$(ls "$TOOLS/sfx"/*.mp3 | wc -l) ses efekti: tık, vuruş, geçiş, bildirim"
}

# What a new film finds in its folder.
start() {
  local vendor=$STUDIO/start/vendor lib=$TOOLS/hyperframes/node_modules
  for plugin in gsap SplitText DrawSVGPlugin MorphSVGPlugin MotionPathPlugin CustomEase TextPlugin; do
    cp "$lib/gsap/dist/$plugin.min.js" "$vendor/"
    sed -i '/^\/\/# sourceMappingURL/d' "$vendor/$plugin.min.js"
  done
  cp "$lib/three/build/three.module.js" "$lib/three/build/three.core.js" "$vendor/"
}

voice() {
  local home=$TOOLS/voice
  mkdir -p "$home/home"
  uv venv -q --clear --python 3.12 "$home/venv"
  VIRTUAL_ENV=$home/venv uv pip install -q --torch-backend cpu "torch==$TORCH" ema-lightning==1.3.0 'seslen-tts[hepsi]==0.3.18' supertonic==1.3.1 soundfile==0.14.0
  cp "$HERE/voices.json" "$home/voices.json"
  # The first words of each voice bring its model.
  local engine
  for engine in ema seslen supertonic; do
    python3 -c "
import json, sys
voice = next(v for v in json.load(open('$home/voices.json')) if v['engine'] == '$engine')
print(json.dumps({'text': 'Merhaba.', 'voice': voice, 'lang': 'tr', 'speed': 1.0, 'wav': '$WORK/$engine.wav'}))" |
      HOME=$home/home "$home/venv/bin/python" "$HERE/../../vps-runner/src/main/resources/studio/speak.py" > /dev/null
    echo "voice $engine: $(stat -c %s "$WORK/$engine.wav") bytes"
  done
  about voice "$(grep -c '"id"' "$home/voices.json") anlatıcı sesi: Türkçe ve 30 dil, bu sunucuda konuşur, ücretsiz"
}

music() {
  mkdir -p "$TOOLS/music"
  curl -fsSL "https://raw.githubusercontent.com/alchaincyf/huashu-motion/$HUASHU_COMMIT/music/catalog.json" -o "$TOOLS/music/catalog.json"
  curl -fsSL "https://raw.githubusercontent.com/alchaincyf/huashu-motion/$HUASHU_COMMIT/music/LICENSE.md" -o "$TOOLS/music/LICENSE.md"
  python3 -c "
import json
for t in json.load(open('$TOOLS/music/catalog.json'))['tracks']: print(t['sha256'], t['file'])" |
    while read -r sum file; do
      echo "$sum  $TOOLS/music/$file" | sha256sum -c --status 2>/dev/null && continue
      curl -fsSL "$MUSIC/$file" -o "$WORK/$file"
      echo "$sum  $WORK/$file" | sha256sum -c --quiet
      mv "$WORK/$file" "$TOOLS/music/$file"
    done
  # The same project finds the beats, also those of music that the user brings along.
  mkdir -p "$TOOLS/music/pulse"
  curl -fsSL "https://raw.githubusercontent.com/alchaincyf/huashu-motion/$HUASHU_COMMIT/cli/lib/beats.js" -o "$TOOLS/music/pulse/beats.js"
  echo 'export class OmError extends Error {}' > "$TOOLS/music/pulse/project.js"
  echo '{"type":"module"}' > "$TOOLS/music/pulse/package.json"
  STUDIO=$TOOLS python3 "$HERE/../../vps-runner/src/main/resources/studio/film.py" music learn
  about music "$(ls "$TOOLS/music"/*.mp3 | wc -l) müzik parçası: vuruşları ve yükseldiği yerler bilinir, ticari kullanım serbest"
}

# Mathematics that moves. Its scenes become clips of the film.
manim() {
  uv venv -q --clear --python 3.12 "$TOOLS/manim"
  VIRTUAL_ENV=$TOOLS/manim uv pip install -q manim==0.22.1 scipy==1.17.1
  about manim "Matematik ve diyagram animasyonları (Manim)"
}

# Formulas for Manim: a small TeX Live with the packages that its scenes use.
tex() {
  curl -fsSL "https://github.com/rstudio/tinytex-releases/releases/download/v$TINYTEX/TinyTeX-1-linux-x86_64-v$TINYTEX.tar.xz" -o "$WORK/tex.tar.xz"
  rm -rf "$TOOLS/tex" "$WORK/tex" && mkdir "$WORK/tex"
  tar -xJf "$WORK/tex.tar.xz" -C "$WORK/tex"
  mv "$(dirname "$(find "$WORK/tex" -maxdepth 3 -type d -name texmf-dist)")" "$TOOLS/tex"
  # An installer that is older than its packages takes none of them.
  "$TOOLS"/tex/bin/*/tlmgr update --self > "$WORK/tlmgr.log"
  "$TOOLS"/tex/bin/*/tlmgr install amsmath babel-english babel-turkish cm-super ctex doublestroke dvisvgm everysel fundus-calligra jknapltx \
    mathastext microtype physics preview ragged2e relsize rsfs setspace standalone tipa wasy wasysym xcolor xkeyval > "$WORK/tlmgr.log" || (tail -5 "$WORK/tlmgr.log" && return 1)
}

# The drawing engine of anidoodle. Every film gets a copy of its sources; the libraries stay here.
doodle() {
  checkout alexgreensh/anidoodle "$ANIDOODLE_COMMIT" "$WORK/anidoodle" '/skills/anidoodle/engine/' '/LICENSE'
  rm -rf "$TOOLS/doodle"
  mv "$WORK/anidoodle/skills/anidoodle/engine" "$TOOLS/doodle"
  cp "$WORK/anidoodle/LICENSE" "$TOOLS/doodle/"
  (cd "$TOOLS/doodle" && PATH=$TOOLS/hyperframes/node/bin:$PATH HOME=$TOOLS/hyperframes/home npm install --omit=optional --no-audit --no-fund --loglevel=error)
  about doodle "Elle çizilmiş gibi canlanan 32 çizim tarzı (anidoodle)"
}

# Instructions for special kinds of films, each with what is different in this studio.
skills() {
  local from=$WORK/skills
  mkdir -p "$from"
  checkout heygen-com/hyperframes "$HYPERFRAMES_COMMIT" "$from/hyperframes" '/skills/hyperframes/references/' '/LICENSE'
  checkout alchaincyf/huashu-motion "$HUASHU_COMMIT" "$from/huashu" '/skills/huashu-motion/references/' '/LICENSE'
  checkout alexgreensh/anidoodle "$ANIDOODLE_COMMIT" "$from/anidoodle" '/skills/anidoodle/SKILL.md' '/skills/anidoodle/references/' '/skills/anidoodle/styles/' '/LICENSE'
  checkout xikhar/papercraft d47993ebd53cb26e9ea9ad8af4a145ef8bfe033b "$from/papercraft" '/skills/papercraft/SKILL.md' '/skills/papercraft/references/' '/skills/papercraft/assets/lib/' '/LICENSE'
  checkout bangtutorial/bang-motion 2383b228dca8497b6d046f7c215ceeb969b79c8a "$from/bang" '/references/' '/assets/*.html' '/LICENSE'
  checkout browser-use/video-use 43cfc566833548093455c9d4a46bd69913b7e552 "$from/video-use" '/skills/manim-video/' '/LICENSE'
  checkout NVlabs/nanolize 940679f08ea7666a84a7cdf4b09557a5a0502dd7 "$from/nanolize" '/nano-code2video/skill/' '/LICENSE'
  checkout kajisho5/ffmpeg-skill 0fb5316d31e568f06b5c96856d1f892d503e3449 "$from/ffmpeg" '/skills/' '/LICENSE'
  checkout lemomo-ai/lemo-opuscar 439b98af08b04400f8fd8a8dd19cd773c0c96532 "$from/lemo" '/styles/*/STYLE.md' '/styles/*/style.json' '/LICENSE'
  checkout feitangyuan/onetake 10ca725efa17697e31fd48394df0921b18509d97 "$from/onetake" '/references/' '/lib/' '/LICENSE'
  python3 -I "$HERE/skills.py" "$from" "$STUDIO/skills"
}

for part in "${PARTS[@]}"; do
  case $part in
    engine | start | voice | music | manim | tex | doodle | skills) echo "== $part" && "$part" ;;
    *) echo "There is no part $part." >&2 && exit 2 ;;
  esac
done
du -sh "$TOOLS"/*
