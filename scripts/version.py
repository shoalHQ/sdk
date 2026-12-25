#!/usr/bin/env python3
"""One version for every SDK. VERSION at the top of the repository is the source; this writes it everywhere else.

    python3 scripts/version.py set 0.4.0   # write VERSION and every manifest, constant and install line
    python3 scripts/version.py check       # fail if any place differs from VERSION (CI runs this)
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
V = r"\d+\.\d+\.\d+"

# file, pattern with one group around the version, how the version is written there
PLACES = [
    ("python/pyproject.toml", rf'^version = "({V})"', "{v}"),
    ("python/src/shoal/_client.py", rf'^VERSION = "({V})"', "{v}"),
    ("typescript/package.json", rf'^  "version": "({V})"', "{v}"),
    ("typescript/src/index.ts", rf'^export const VERSION = "({V})"', "{v}"),
    ("react-native/package.json", rf'^  "version": "({V})"', "{v}"),
    ("react-native/package.json", rf'"@useshoal/sdk": ">=({V})"', "{v}"),
    ("react-native/package-lock.json", rf'^  "version": "({V})"', "{v}"),
    ("react-native/package-lock.json", rf'"@useshoal/react-native",\n      "version": "({V})"', "{v}"),
    ("react-native/package-lock.json", rf'"@useshoal/sdk": ">=({V})"', "{v}"),
    ("go/client.go", rf'^const Version = "({V})"', "{v}"),
    ("ruby/lib/shoal/version.rb", rf'VERSION = "({V})"', "{v}"),
    ("php/src/Shoal.php", rf"public const VERSION = '({V})'", "{v}"),
    ("rust/Cargo.toml", rf'^version = "({V})"', "{v}"),
    ("rust/Cargo.lock", rf'^name = "useshoal"\nversion = "({V})"', "{v}"),
    ("rust/README.md", rf'^useshoal = "(\d+\.\d+)"', "{mm}"),
    ("java/pom.xml", rf"<artifactId>shoal</artifactId>\s*<version>({V})</version>", "{v}"),
    ("java/src/main/java/com/useshoal/Shoal.java", rf'VERSION = "({V})"', "{v}"),
    ("java/README.md", rf"<version>({V})</version>", "{v}"),
    ("android/build.gradle.kts", rf'^version = "({V})"', "{v}"),
    ("android/src/main/kotlin/com/useshoal/android/ShoalComputer.kt", rf'"shoal-android/({V})"', "{v}"),
    ("android/src/main/kotlin/com/useshoal/android/RunStream.kt", rf'"shoal-android/({V})"', "{v}"),
    ("android/README.md", rf'com\.useshoal:shoal-android:({V})', "{v}"),
    ("swift/Sources/Shoal/ShoalComputer.swift", rf'"shoal-swift/({V})"', "{v}"),
    ("swift/Sources/Shoal/RunStream.swift", rf'"shoal-swift/({V})"', "{v}"),
    ("swift/README.md", rf'from: "({V})"', "{v}"),
]


def places(v):
    mm = ".".join(v.split(".")[:2])
    for path, pat, fmt in PLACES:
        yield ROOT / path, re.compile(pat, re.M), fmt.format(v=v, mm=mm)


def check():
    want = (ROOT / "VERSION").read_text().strip()
    bad = []
    for path, rx, expect in places(want):
        m = rx.search(path.read_text())
        if not m:
            bad.append(f"{path.relative_to(ROOT)}: no version found")
        elif m.group(1) != expect:
            bad.append(f"{path.relative_to(ROOT)}: {m.group(1)}, want {expect}")
    if bad:
        sys.exit("versions differ from VERSION (" + want + "):\n  " + "\n  ".join(bad) + "\nrun: python3 scripts/version.py set " + want)
    print("every SDK is at", want)


def set_version(v):
    if not re.fullmatch(V, v):
        sys.exit("a version is X.Y.Z")
    (ROOT / "VERSION").write_text(v + "\n")
    for path, rx, new in places(v):
        text = path.read_text()
        m = rx.search(text)
        if not m:
            sys.exit(f"{path.relative_to(ROOT)}: no version found")
        path.write_text(text[: m.start(1)] + new + text[m.end(1):])
    check()


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "set":
        set_version(sys.argv[2])
    elif len(sys.argv) == 2 and sys.argv[1] == "check":
        check()
    else:
        sys.exit(__doc__)
