"""Prints the failing tests of JUnit XML result folders as Markdown (for the job summary)."""
import glob
import os
import sys
import xml.etree.ElementTree as ET

rows = []
for root in sys.argv[1:]:
    for path in glob.glob(os.path.join(root, "**", "*.xml"), recursive=True):
        try:
            suite = ET.parse(path).getroot()
        except ET.ParseError:
            continue
        for case in suite.iter("testcase"):
            for bad in list(case.findall("failure")) + list(case.findall("error")):
                msg = (bad.get("message") or bad.text or "").strip().splitlines()
                rows.append((case.get("classname", ""), case.get("name", ""), (msg[0] if msg else "")[:200]))
print("## Başarısız testler\n")
if not rows:
    print("JUnit sonucunda başarısız test yok (derleme veya yapılandırma hatası olabilir; günlüğe bakın).")
for cls, name, msg in rows[:60]:
    print(f"- `{cls}.{name}`: {msg}")
