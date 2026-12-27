#!/usr/bin/env bash
# Puts the library of skills into the toolbox of a runner, as the tool `skills`.
#   install.sh [HOME_OF_THE_TOOLBOX]
# It needs git and python3. Every source stands at a fixed commit in sources.json. A second run brings the library to that state again.
set -euo pipefail

TOOLBOX=${1:-/opt/workspaces/tool-endpoints/abilities/toolbox}
HERE=$(cd "$(dirname "$0")" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

fetch() { # owner/name commit paths...
  local target=$WORK/${1/\//__} repo=$1 commit=$2
  shift 2
  git init -q "$target"
  git -C "$target" remote add origin "https://github.com/$repo.git"
  git -C "$target" sparse-checkout set --no-cone "$@"
  git -C "$target" fetch -q --depth 1 --filter=blob:none origin "$commit"
  git -C "$target" checkout -q FETCH_HEAD
}
export -f fetch
export WORK

python3 -I - "$HERE/sources.json" <<'PY' | xargs -P 6 -L 1 bash -c 'set -e; fetch "$@"' _
import json, sys
for s in json.load(open(sys.argv[1]))["sources"]:
    whole = any(p in (".", "**") for p in s["paths"])
    print(s["repo"], s["commit"], *(["/*"] if whole else ["/" + p.split("*")[0].rstrip("/") + "/" if not p.startswith("*") else "/" + p + "/" for p in s["paths"]]))
PY

mkdir -p "$TOOLBOX/skills" "$TOOLBOX/bin"
python3 -I "$HERE/library.py" "$WORK" "$TOOLBOX/skills/library"
install -m 755 "$HERE/skills" "$TOOLBOX/skills/skills"
ln -sfn ../skills/skills "$TOOLBOX/bin/skills"
count=$(python3 -c "import json; print(len(json.load(open('$TOOLBOX/skills/library/index.json'))))")
echo "$count beceri: tasarım, web, mobil, veri, bilim, finans, oyun, Blender, belge ve iş. Alışılmadık bir işe başlamadan önce: skills find \"english words\" ve skills get AD" > "$TOOLBOX/skills/ABOUT"
du -sh "$TOOLBOX/skills"
