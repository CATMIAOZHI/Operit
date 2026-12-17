"""Writes loader-info.c: where pokedata_workaround sits from _start in the loader.
Same as PRoot's loader-info.awk, for builds without awk."""
import re, subprocess, sys

readelf, loader, out = sys.argv[1:4]
symbols = {}
for line in subprocess.run([readelf, "-s", loader], capture_output=True, text=True, check=True).stdout.splitlines():
    parts = line.split()
    if len(parts) >= 8 and parts[-1] in ("pokedata_workaround", "_start"):
        symbols[parts[-1]] = int(parts[1], 16)
offset = symbols["pokedata_workaround"] - symbols["_start"]
with open(out, "w", newline="\n") as f:
    f.write("#include <unistd.h>\nconst ssize_t offset_to_pokedata_workaround=%d;\n" % offset)
