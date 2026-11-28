#!/usr/bin/env python3
"""Pack aapt2 output plus classes.dex and META-INF/xposed/ metadata into an APK."""
import os
import shutil
import sys
import zipfile


def main():
    if len(sys.argv) != 5:
        print("usage: pack.py <base.apk> <out.apk> <classes.dex> <meta_dir>")
        return 2
    base, out, dex, meta_dir = sys.argv[1:5]
    shutil.copyfile(base, out)
    with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED) as z:
        z.write(dex, "classes.dex")
        for root, _dirs, files in os.walk(meta_dir):
            for name in sorted(files):
                path = os.path.join(root, name)
                z.write(path, os.path.relpath(path, meta_dir))
    with zipfile.ZipFile(out) as z:
        names = z.namelist()
    print("packed:", out, "entries:", len(names))
    for name in names:
        print("   ", name)
    return 0


if __name__ == "__main__":
    sys.exit(main())
