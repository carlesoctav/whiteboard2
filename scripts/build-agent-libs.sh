#!/usr/bin/env bash
# Prepares the Linux libraries that agy (Google's Antigravity CLI for arm64 Linux) needs to run in the app.
# agy itself is not included; the app downloads it. Needs curl, ar, xz, python3 and zig (or mise).
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
libs="$root/androidApp/src/main/jniLibs/arm64-v8a"
assets="$root/androidApp/src/main/assets/agent-libs"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fetch() { # path in the Debian archive, SHA-256
  curl -sfL --retry 3 "https://deb.debian.org/debian/$1" -o "$work/p.deb"
  echo "$2  $work/p.deb" | sha256sum -c --quiet -
  (cd "$work" && ar p p.deb data.tar.xz | tar -xJ --no-same-owner)
}
fetch pool/main/g/glibc/libc6_2.31-13+deb11u11_arm64.deb baaa9aa184e2f21738c5819055e6740cc5b22f198e3f416e33f82b40ff6933d8
rm -rf "$assets"
mkdir -p "$libs" "$assets"
from="$work/lib/aarch64-linux-gnu"
# Android only lets an app start programs from its native library folder, and packs only lib*.so.
cp -L "$from/ld-linux-aarch64.so.1" "$libs/libldlinux.so"
for lib in ld-linux-aarch64.so.1 libc.so.6 libm.so.6 libdl.so.2 libpthread.so.0 librt.so.1 libresolv.so.2 libnss_dns.so.2 libnss_files.so.2; do
  cp -L "$from/$lib" "$assets/$lib"
done
# Android does not allow set_robust_list. glibc makes that call before the shim is loaded, and works without it.
python3 -I - "$assets/libpthread.so.0" <<'PY'
import struct, sys
path = sys.argv[1]
code = bytearray(open(path, "rb").read())
MOV_X8_99, SVC_0, MOV_X0_0 = 0xD2800008 | (99 << 5), 0xD4000001, 0xD2800000
patched = 0
for i in range(0, len(code) - 32, 4):
    if struct.unpack_from("<I", code, i)[0] != MOV_X8_99:
        continue
    for j in range(i + 4, i + 32, 4):
        if struct.unpack_from("<I", code, j)[0] == SVC_0:
            struct.pack_into("<I", code, j, MOV_X0_0)
            patched += 1
            break
assert patched == 3, f"expected 3 calls, found {patched}"
open(path, "wb").write(code)
PY
zig=(zig)
command -v mise >/dev/null && zig=(mise x zig@0.16.0 -- zig)
"${zig[@]}" cc -target aarch64-linux-gnu.2.31 -nostdlib -shared -fPIC -Os \
  -o "$assets/libshim.so" "$root/androidApp/src/main/agent/shim.c"
ls -l "$libs/libldlinux.so" "$assets"
