#!/usr/bin/env bash
# Puts programs into the toolbox of a runner, where every job finds them (abilities/Toolbox.kt).
#   install.sh [HOME_OF_THE_TOOLBOX] [part ...]     without a part, all of them
# It needs curl, unzip and uv. Versions are fixed. A part that is there is replaced only when it is named or comes by again.
set -euo pipefail

TOOLBOX=${1:-/opt/workspaces/tool-endpoints/abilities/toolbox}
shift || true
PARTS=("$@")
[ ${#PARTS[@]} -gt 0 ] || PARTS=(node markitdown scrapling crawl4ai pylab sculta rea fast-anything astryx repowise office blender godot)

NODE=24.24.0
BLENDER=5.2.6
GODOT=4.8-stable
LIBREOFFICE=26.2.7

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$TOOLBOX/bin"

# The command [2] of the tool [1], which runs the lines on standard input. $HERE is the folder of the tool.
command_of() {
  { echo '#!/bin/sh'; echo "HERE=$TOOLBOX/$1"; cat; } > "$TOOLBOX/$1/$2"
  chmod 755 "$TOOLBOX/$1/$2"
  ln -sfn "../$1/$2" "$TOOLBOX/bin/$2"
}

about() { cat > "$TOOLBOX/$1/ABOUT"; }

python_tool() { # name packages...
  local home=$TOOLBOX/$1
  shift
  mkdir -p "$home"
  uv venv -q --clear --python 3.12 "$home/venv"
  VIRTUAL_ENV=$home/venv uv pip install -q "$@"
}

node_tool() { # name packages...
  local home=$TOOLBOX/$1
  shift
  mkdir -p "$home"
  echo '{"private":true}' > "$home/package.json"
  (cd "$home" && PATH=$TOOLBOX/.node/bin:$PATH HOME=$home/home npm install --no-audit --no-fund --loglevel=error "$@")
}

# Some tools want a newer Node than the server has. It is hidden, so nobody takes it for a tool.
node() {
  curl -fsSL "https://nodejs.org/dist/v$NODE/node-v$NODE-linux-x64.tar.xz" -o "$WORK/node.tar.xz"
  curl -fsSL "https://nodejs.org/dist/v$NODE/SHASUMS256.txt" | grep " node-v$NODE-linux-x64.tar.xz\$" | sed "s| .*|  $WORK/node.tar.xz|" | sha256sum -c --quiet
  rm -rf "$TOOLBOX/.node" && mkdir "$TOOLBOX/.node"
  tar -xJf "$WORK/node.tar.xz" -C "$TOOLBOX/.node" --strip-components=1 --exclude='*/include' --exclude='*/share' --exclude='*.md'
}

markitdown() {
  python_tool markitdown 'markitdown[pdf,docx,pptx,xlsx,xls,outlook]==0.1.10'
  command_of markitdown markitdown <<< 'exec "$HERE/venv/bin/markitdown" "$@"'
  about markitdown <<< 'PDF, Word, Excel, PowerPoint, HTML ve e-posta dosyasını Markdown metnine çevirir.
Örnek: markitdown rapor.pdf -o rapor.md'
}

scrapling() {
  python_tool scrapling 'scrapling[shell]==0.5.4'
  HOME=$TOOLBOX/scrapling/home PLAYWRIGHT_BROWSERS_PATH=$TOOLBOX/.browsers "$TOOLBOX/scrapling/venv/bin/scrapling" install > "$WORK/scrapling.log" 2>&1 || (tail -5 "$WORK/scrapling.log" && return 1)
  command_of scrapling scrapling <<< 'HOME=$HERE/home PLAYWRIGHT_BROWSERS_PATH=$HERE/../.browsers exec "$HERE/venv/bin/scrapling" "$@"'
  about scrapling <<< 'Sayfadan içerik çeker; düz istekle (get) ya da JavaScript çalıştıran tarayıcıyla (fetch), CSS seçici ile.
Örnek: scrapling extract get https://example.com sayfa.md --css-selector "main"'
}

crawl4ai() {
  python_tool crawl4ai crawl4ai==0.9.7
  HOME=$TOOLBOX/crawl4ai/home PLAYWRIGHT_BROWSERS_PATH=$TOOLBOX/.browsers "$TOOLBOX/crawl4ai/venv/bin/python" -m playwright install --no-shell chromium > "$WORK/crawl4ai.log" 2>&1 || (tail -5 "$WORK/crawl4ai.log" && return 1)
  command_of crawl4ai crwl <<< 'HOME=$HERE/home PLAYWRIGHT_BROWSERS_PATH=$HERE/../.browsers exec "$HERE/venv/bin/crwl" "$@"'
  about crawl4ai <<< 'Bir siteyi bağlantılarını izleyerek gezer ve sayfaları Markdown verir.
Örnek: crwl https://example.com -o markdown; bütün site için: crwl https://docs.example.com --deep-crawl bfs --max-pages 10'
}

# Data, finance, machine learning and meshes in one Python, so that a job does not install them each time.
pylab() {
  python_tool pylab numpy==2.5.5 pandas==3.1.2 polars==2.2.0 duckdb==2.0.1 scipy==1.18.1 scikit-learn==1.10.0 statsmodels==0.15.0 matplotlib==3.11.2 plotly==7.3.0 openpyxl==3.1.5 \
    xgboost==3.5.0 lightgbm==4.7.0 optuna==5.1.0 arch==9.0.0 hmmlearn==0.3.3 ruptures==1.1.10 \
    yfinance==1.9.0 ta==0.11.0 pandas-ta-classic==0.9.0 riskfolio-lib==8.0.2 backtesting==0.6.6 vectorbt mplfinance==0.12.10b0 six ccxt==4.5.99 edgartools==6.8.0 fredapi==0.5.2 \
    financedatabase==2.5.2 smartmoneyconcepts==0.0.27 pyfolio-reloaded==0.10.3 finnhub-python==2.4.30 alpaca-py==0.45.0 alpha-vantage==3.0.0 databento==0.94.0 massive==2.15.0 \
    python-pptx python-docx pypdf pdfplumber reportlab pillow lxml defusedxml \
    trimesh==5.2.6 manifold3d==4.0.0 fast-simplification==0.2.0
  command_of pylab pylab <<< 'MPLBACKEND=${MPLBACKEND:-Agg} exec "$HERE/venv/bin/python" "$@"'
  about pylab <<< 'Hazır kitaplıklı Python: pandas, polars, duckdb, scikit-learn, xgboost, lightgbm, optuna, statsmodels, arch, matplotlib, plotly; finans: yfinance, ccxt, edgartools, ta, vectorbt, backtesting, riskfolio, mplfinance; belge: python-pptx, python-docx, pypdf, pdfplumber, reportlab; 3B: trimesh.
Örnek: pylab analiz.py'
}

sculta() {
  node_tool sculta sculta-3d@0.5.1
  command_of sculta sculta <<< 'PATH=$HERE/../.node/bin:$PATH exec "$HERE/node_modules/.bin/sculta" "$@"'
  about sculta <<< 'Kısa bir metinden ölçülü 3B parça yapar: GLB, STL ya da STEP dosyası ve resmi. Önce: sculta --help
Örnek: sculta eval --strict --out parca.glb --render parca.png < parca.scu'
}

rea() {
  node_tool rea rea-agents@7.2.0
  command_of rea rea <<< 'PATH=$HERE/../.node/bin:$PATH HOME=$HERE/home exec "$HERE/node_modules/.bin/rea" "$@"'
  about rea <<< 'Electron ve JavaScript uygulamasını kaynağı olmadan inceler: modüller, uç noktalar, sürüm karşılaştırma. JAR, ELF ve EXE için Ghidra ister, o kurulu değil. Yalnızca senin olan ya da izinli dosyalarda.
Örnek: rea analyze uygulama.asar --detail summary'
}

fast-anything() {
  node_tool fast-anything @el4cteo/fast-anything@4.0.1
  command_of fast-anything fast-anything <<< 'PATH=$HERE/../.node/bin:$PATH HOME=$HERE/home exec "$HERE/node_modules/.bin/fast-anything" "$@"'
  about fast-anything <<< 'Yavaş bir komutun nerede zaman harcadığını ölçer ve değişikliği önce/sonra karşılaştırır.
Örnek: fast-anything scan --quick -- node bench.js'
}

astryx() {
  node_tool astryx @astryxdesign/cli@0.7.36
  command_of astryx astryx <<< 'PATH=$HERE/../.node/bin:$PATH HOME=$HERE/home exec "$HERE/node_modules/.bin/astryx" "$@"'
  about astryx <<< 'Meta Astryx tasarım sisteminin bileşenleri, şablonları ve belgeleri (React).
Örnek: astryx search "date picker"; astryx component Button'
}

repowise() {
  python_tool repowise repowise==0.65.0
  command_of repowise repowise <<< 'HOME=$HERE/home exec "$HERE/venv/bin/repowise" "$@"'
  about repowise <<< 'Bir deponun sağlığını ölçer: riskli dosyalar, ölü kod, birlikte değişen dosyalar. Dizinini depoya yazar, sonunda .repowise klasörünü sil.
Örnek: repowise --help'
}

# What the skills for documents call: LibreOffice without a screen, and the JavaScript that writes slides and documents.
office() {
  local folder=https://download.documentfoundation.org/libreoffice/stable/$LIBREOFFICE/deb/x86_64
  local file=LibreOffice_${LIBREOFFICE}_Linux_x86-64_deb.tar.gz
  curl -fsSL "$folder/$file" -o "$WORK/$file"
  curl -fsSL "$folder/$file.sha256" | (cd "$WORK" && sha256sum -c --quiet)
  mkdir -p "$WORK/office" "$TOOLBOX/office"
  tar -xzf "$WORK/$file" -C "$WORK/office" --strip-components=2 --wildcards '*/DEBS/*.deb'
  rm -rf "$TOOLBOX/office/program"
  for deb in "$WORK"/office/*.deb; do
    case $deb in *kde*|*gnome*|*desktop-integration*|*freedesktop*|*debian-menus*) ;; *) dpkg-deb -x "$deb" "$WORK/office/tree" ;; esac
  done
  mv "$WORK"/office/tree/opt/libreoffice* "$TOOLBOX/office/program"
  node_tool office pptxgenjs docx react react-dom react-icons sharp
  command_of office soffice <<< 'exec "$HERE/program/program/soffice" --headless --norestore "-env:UserInstallation=file://${TMPDIR:-/tmp}/office-$$" "$@"'
  command_of office officejs <<< 'NODE_PATH=$HERE/node_modules exec node "$@"'
  about office <<< 'LibreOffice ekransız (soffice): sunum, belge ve tabloyu PDF yapar, formülleri hesaplar. officejs: pptxgenjs, docx, react-icons ve sharp hazır Node; npm install gerekmez.
Örnek: officejs sunum.js; soffice --convert-to pdf sunum.pptx; resimleri için pdftoppm -r 60 -png sunum.pdf slayt'
}

blender() {
  local file=blender-$BLENDER-linux-x64.tar.xz
  curl -fsSL "https://download.blender.org/release/Blender${BLENDER%.*}/$file" -o "$WORK/$file"
  curl -fsSL "https://download.blender.org/release/Blender${BLENDER%.*}/blender-$BLENDER.sha256" | grep " $file\$" | (cd "$WORK" && sha256sum -c --quiet)
  rm -rf "$TOOLBOX/blender" && mkdir "$TOOLBOX/blender"
  tar -xJf "$WORK/$file" -C "$TOOLBOX/blender" --strip-components=1
  mv "$TOOLBOX/blender/blender" "$TOOLBOX/blender/blender.bin"
  command_of blender blender <<< 'exec "$HERE/blender.bin" --background --factory-startup "$@"'
  about blender <<< 'Blender, ekransız: Python betiğiyle model, animasyon, GLB/FBX çevirme ve Cycles ile görüntü (yalnızca işlemci, düşük örnek sayısı kullan). Becerileri: skills list blender
Örnek: blender --python sahne.py'
}

godot() {
  local file=Godot_v${GODOT}_linux.x86_64
  curl -fsSL "https://github.com/godotengine/godot/releases/download/$GODOT/$file.zip" -o "$WORK/$file.zip"
  curl -fsSL "https://github.com/godotengine/godot/releases/download/$GODOT/SHA512-SUMS.txt" | grep " $file.zip\$" | (cd "$WORK" && sha512sum -c --quiet)
  mkdir -p "$TOOLBOX/godot"
  unzip -q -o "$WORK/$file.zip" -d "$TOOLBOX/godot"
  mv "$TOOLBOX/godot/$file" "$TOOLBOX/godot/godot.bin"
  # Not "godot" or "godot4": a server can have one of its own, and that one comes first on the PATH.
  command_of godot godot-headless <<< 'HOME=$HERE/home exec "$HERE/godot.bin" --headless "$@"'
  about godot <<< 'Godot oyun motoru, ekransız: projeyi içe aktarır, betikleri ve testleri çalıştırır. Becerileri: skills list oyun
Örnek: godot-headless --path oyun --import; godot-headless --path oyun --script res://tests/run.gd'
}

for part in "${PARTS[@]}"; do
  echo "== $part"
  [ "$part" = node ] || mkdir -p "$TOOLBOX/$part"
  "$part"
  [ "$part" = node ] || du -sh "$TOOLBOX/$part"
done
