#!/usr/bin/env python3
"""Stops private data and unwanted names on their way out of this machine (see BEFORE_COMMIT.md).

  private_check.py staged            what is about to be committed (hook pre-commit)
  private_check.py message <file>    a commit message (hook commit-msg)
  private_check.py push              the commits about to be pushed, from git's pre-push input (hook pre-push)
  private_check.py range <a>..<b>    the added lines, file names and messages of these commits
  private_check.py files <path>…     finished files: an APK or an archive is looked through inside, one level deep
  private_check.py sources <path>…   source archives with others' code in them: this machine's own list only
  private_check.py install           puts the three hooks into this checkout (worktrees share them)

The general patterns are here. The personal ones – names, addresses, serial numbers, companies not to name – are in a
file of this machine's own, never in the repository: ~/.klipp/private-patterns.txt, one regular expression a line,
"source: …" for what our own code and messages may not say but others' licence texts and libraries in a finished file
do (companies, any e-mail address), "allow: …" for what may stand. Without that file nothing passes: a check that knows nothing must not say yes.
"""
import os, re, subprocess, sys, tarfile, zipfile

LOCAL = os.path.expanduser("~/.klipp/private-patterns.txt")
GENERAL = [
    ("home folder", r"/Users/(?!runner\b|\.\.\.|<|\$|\*)[A-Za-z][\w.-]+/|/home/(?!runner\b|user\b|<|\$)[a-z][\w.-]+/[\w.]|[A-Z]:\\+Users\\+\w+"),
    ("local network address", r"(?<![\d.])(?:192\.168|10\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}(?![\d.])"),
    ("phone on adb", r"adb-[A-Za-z0-9]{6,}-[A-Za-z0-9]{4,}"),
    ("key or token", r"-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----|\bgh[pousr]_[A-Za-z0-9]{30,}|\bgithub_pat_\w{30,}|\bAKIA[0-9A-Z]{16}\b|\bAIza[\w-]{35}\b|\bsk-[A-Za-z0-9_-]{24,}"),
    ("password", r"(?i)\b(?:storePassword|keyPassword|password|passwd)\s*[=:]\s*[\"'][^\"'$<{\s]{4,}[\"']"),
]
FILES = re.compile(r"(?i)(?:^|/)(?:[^/]*\.(?:jks|keystore|p12|pem)|keystore\.properties|local\.properties|\.env(?:\..*)?|\.DS_Store|private-patterns\.txt)$")
SELF = {"tools/release/private_check.py"}


def patterns():
    if not os.path.isfile(LOCAL):
        sys.exit(f"private check: {LOCAL} is missing – nothing is let through without it (BEFORE_COMMIT.md)")
    own, source, allow = [], [], []
    for line in open(LOCAL, encoding="utf-8"):
        line = line.strip()
        if not line or line.startswith("#"): continue
        kind = allow if line.startswith("allow:") else source if line.startswith("source:") else own
        kind.append(re.sub(r"^(allow|source):\s*", "", line))
    if not own: sys.exit(f"private check: {LOCAL} has no patterns")
    return [(n, re.compile(p)) for n, p in GENERAL if sys.argv[1] != "sources"] + [("own list", re.compile(p, re.I)) for p in own] + \
        ([] if sys.argv[1] in ("files", "sources") else [("not in our code", re.compile(p, re.I)) for p in source]), [re.compile(p, re.I) for p in allow]


RULES, ALLOW = patterns() if len(sys.argv) > 1 and sys.argv[1] != "install" else ([], [])
found = []


def look(where, text):
    for name, rx in RULES:
        for m in rx.finditer(text):
            # allowed only where the allowed text covers the find itself
            if any(a.start() <= m.start() and a.end() >= m.end() for al in ALLOW for a in al.finditer(text)): continue
            found.append((where, name, text[max(0, m.start() - 30):m.end() + 30].strip()[:140]))


def git(*a):
    return subprocess.run(["git", *a], check=True, capture_output=True).stdout.decode("utf-8", "replace")


def diff(label, text):
    path = "?"
    for l in text.split("\n"):
        if l.startswith("+++ "):
            path = l[6:].strip() if l.startswith("+++ b/") else l[4:]
            if FILES.search(path): found.append((f"{label} {path}", "file that must stay here", path))
        elif l.startswith("+") and path not in SELF:
            look(f"{label} {path}", l[1:])


def message(where, text):
    look(where, re.sub(r"(?im)^(?:co-authored|signed-off)-by:.*$", "", text))


def commits(revs):
    for c in git("rev-list", "--reverse", *revs).split():
        message(f"{c[:8]} message", git("show", "-s", "--format=%B", c))
        diff(c[:8], git("show", "--format=", "--text", "-U0", "-m", "--first-parent", c))


def blob(where, data):
    look(where, data.decode("latin-1"))


def files(paths):
    for p in paths:
        base = os.path.basename(p)
        if zipfile.is_zipfile(p):
            with zipfile.ZipFile(p) as z:
                for i in z.infolist():
                    if not i.is_dir(): blob(f"{base}: {i.filename}", z.read(i))
        elif tarfile.is_tarfile(p):
            with tarfile.open(p) as t:
                for i in t:
                    if i.isfile() and not i.name.endswith("private_check.py"): blob(f"{base}: {i.name}", t.extractfile(i).read())
        else: blob(base, open(p, "rb").read())


def install():
    hooks = os.path.join(git("rev-parse", "--path-format=absolute", "--git-common-dir").strip(), "hooks")
    # (a checkout of an older commit has no script: the hook then uses the main one's)
    script = os.path.abspath(__file__)
    for hook, what in (("pre-commit", "staged"), ("commit-msg", 'message "$1"'), ("pre-push", "push")):
        p = os.path.join(hooks, hook)
        if os.path.exists(p) and "private_check" not in open(p).read(): sys.exit(f"{p} is there already – not replaced")
        with open(p, "w") as f: f.write(f'#!/bin/sh\n# BEFORE_COMMIT.md\nexec python3 "{script}" {what}\n')
        os.chmod(p, 0o755)
        print("installed", hook)


def main():
    what = sys.argv[1] if len(sys.argv) > 1 else ""
    if what == "install": return install()
    if what == "staged": diff("staged", git("diff", "--cached", "--text", "-U0"))
    elif what == "message": message("message", "\n".join(l for l in open(sys.argv[2], encoding="utf-8") if not l.startswith("#")))
    elif what == "range": commits([sys.argv[2]])
    elif what == "push":
        for l in sys.stdin:
            ref, new, _, old = l.split()
            if set(new) == {"0"}: continue
            commits([new, "--not", "--remotes"] if set(old) == {"0"} else [new, "^" + old, "--not", "--remotes"])
    elif what in ("files", "sources"): files(sys.argv[2:])
    else: sys.exit(__doc__)
    if found:
        print(f"PRIVATE CHECK: {len(found)} finds – stopped (BEFORE_COMMIT.md)", file=sys.stderr)
        for w, n, t in found[:40]: print(f"  {w}\n    {n}: {t!r}", file=sys.stderr)
        sys.exit(1)
    print("private check: nothing found")


main()
