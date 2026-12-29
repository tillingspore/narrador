#!/usr/bin/env python3
"""Acusa chamadas Java do núcleo que não existem no Android (os testes rodam na JVM e não pegam).

Uso, depois de compilar: JAVAP=$JAVA_HOME/bin/javap python3 -I conferir_api.py \
    ~/Android/Sdk/platforms/android-36/data/api-versions.xml nucleo/build/classes/kotlin/main
"""
import glob, os, re, subprocess, sys, xml.etree.ElementTree as E
api = {c.get("name"): c for c in E.parse(sys.argv[1]).getroot().findall("class")}
def since(cls, name, desc, seen=None):
    c = api.get(cls)
    if c is None: return None
    base = int(float(c.get("since", "1")))
    for m in c.findall("method" if desc.startswith("(") else "field"):
        n = m.get("name")
        if (n == name + desc[:desc.index(")")+1] or n.startswith(name + desc[:desc.index(")")+1])) if desc.startswith("(") else n == name:
            return max(base, int(float(m.get("since", base))))
    for p in c.findall("extends") + c.findall("implements"):
        r = since(p.get("name"), name, desc)
        if r is not None: return max(r, int(float(p.get("since", "1"))))
    return None
files = [f for d in sys.argv[2:] for f in glob.glob(d + "/**/*.class", recursive=True)]
out = subprocess.run([os.environ["JAVAP"], "-c", "-p", *files], capture_output=True, text=True).stdout
bad = {}; cls = ""
for line in out.splitlines():
    if re.match(r"^\S.*\b(class|interface)\b", line): cls = line.split("{")[0].strip()
    m = re.search(r"// (?:InterfaceMethod|Method|Field) ((?:java|javax)/[\w/$]+)\.\"?([\w<>$]+)\"?:(\S+)", line)
    if m:
        s = since(*m.groups())
        if (s is None or s > 29) and m.group(1) != 'java/lang/StringBuilder': bad.setdefault((".".join(m.groups()[:2]), m.group(3), s), set()).add(cls.split()[-1] if cls else "?")
print(len(files), "classes;", len(bad), "chamadas indisponíveis no minSdk 29")
if not files: sys.exit("compile o núcleo antes")
for k, v in sorted(bad.items(), key=str): print(k[0], k[1], "desde API", k[2], "| em", sorted(v)[:3])
sys.exit(1 if bad else 0)
