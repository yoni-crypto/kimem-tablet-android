#!/bin/sh
# Builds what "Kimem on this tablet" runs Kimem with (all open source, no Kimem code): Node from Termux's
# Android builds and the libraries it needs, the Android build of argon2 (password checks), and PGlite
# (Postgres in WebAssembly). Prints kimem-runtime-<tag>.tar.gz; publish it as a release of this repo:
#
#   sh scripts/make-runtime.sh /tmp/rt && gh release create runtime-<tag> /tmp/rt/kimem-runtime-<tag>.tar.gz
#
# Android runs native code only from the app's own native folder, under names like libX.so: every
# library is renamed (and the names inside each one changed to match) so it can live there, next to
# libnode.so, the node program itself. The Termux packages are pinned with their checksums; Termux
# drops old versions, so a newer Node means new pins here (and a new tag).
set -eu
OUT="${1:?folder for the result}"
TERMUX=https://packages.termux.dev/apt/termux-main
TAG=node24.22.3-pglite0.6.1-r2
PGLITE=0.6.1
ARGON2=2.2.2
# argon2 built from source for plain ARMv8.0 (.github/workflows/argon2.yml): npm's Android build uses
# ARMv8.1 atomics and dies with SIGILL on chips like the Snapdragon 662 (Galaxy Tab A7).
ARGON2_URL=https://github.com/yoni-crypto/kimem-tablet-android/releases/download/argon2-2.2.2-armv8a/libkargon2.so
ARGON2_SHA256=194bc8fe4ef9fd869516809a2cc6b4f3c50eb49bdb6783ea6023137df0ec2ec8
PATCHELF=0.19.3.0

# name  file in the Termux pool  sha256
PKGS="
nodejs-lts pool/main/n/nodejs-lts/nodejs-lts_24.22.3_aarch64.deb 80edcc73db025db0baa09be27e3d65a16e6f2a72ab925f1873a1b808ab857c28
c-ares pool/main/c/c-ares/c-ares_1.34.9_aarch64.deb 623d84855e176f3f2a415d24c0e1d2f529356f4b5439bb3313e6d7ff0da4585c
libc++ pool/main/libc/libc++/libc++_30_aarch64.deb 53d0b84a7ba7459024257cb94d5b136fe13ef858567f65a8064b35950799f2ca
libicu pool/main/libi/libicu/libicu_79.1_aarch64.deb 83c980a010e957738e3567127801d66a1b9bd7e404a4fda98788048ee57d606c
libsqlite pool/main/libs/libsqlite/libsqlite_3.54.1-2_aarch64.deb 3f6368dbaa1faf4d6edf2844f6312d5eea25ebf1aea5912bd5cf622f7cb0083c
openssl pool/main/o/openssl/openssl_1:3.6.5_aarch64.deb a2fb7856875e63ef6b90442752e05974813372c3ca86d2513a78ea43c67a0f8b
zlib pool/main/z/zlib/zlib_1.4_aarch64.deb e3027565ae50bcd8ba5113c988b589754ae192c9cc3e6afbe3e4ed7c06b2598e
"
# Termux's name for each library -> its name in the app
RENAME="
libz.so.1 libkz.so
libcares.so libkcares.so
libsqlite3.so libksqlite3.so
libcrypto.so.3 libkcrypto.so
libssl.so.3 libkssl.so
libicui18n.so.79 libkicui18n.so
libicuuc.so.79 libkicuuc.so
libicudata.so.79 libkicudata.so
libc++_shared.so libkcxx.so
"

W="$(mktemp -d)"
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/debs" "$W/root" "$W/rt/jniLibs/arm64-v8a" "$OUT"
LIB="$W/rt/jniLibs/arm64-v8a"

echo "$PKGS" | while read -r name file sum; do
  [ -n "$name" ] || continue
  echo "termux: $name"
  curl -fsSL --retry 3 -o "$W/debs/$name.deb" "$TERMUX/$(echo "$file" | sed 's/:/%3A/g')"
  echo "$sum  $W/debs/$name.deb" | sha256sum -c --quiet
  (cd "$W/debs" && ar x "$name.deb" data.tar.xz && tar -C "$W/root" -xJf data.tar.xz && rm data.tar.xz)
done
T="$W/root/data/data/com.termux/files/usr"

echo "patchelf $PATCHELF"
python3 -m pip download -q --only-binary :all: --no-deps -d "$W/pe" "patchelf==$PATCHELF"
python3 -I -m zipfile -e "$W"/pe/patchelf-*.whl "$W/pe/x"
PE=$(find "$W/pe/x" -name patchelf -type f | head -1)
chmod +x "$PE"

rename_needed() {
  "$PE" --remove-rpath "$1"
  echo "$RENAME" | while read -r from to; do
    if [ -n "$from" ]; then "$PE" --replace-needed "$from" "$to" "$1"; fi
  done
}
echo "$RENAME" | while read -r from to; do
  [ -n "$from" ] || continue
  cp -L "$T/lib/$from" "$LIB/$to"
  chmod u+w "$LIB/$to"
  rename_needed "$LIB/$to"
  "$PE" --set-soname "$to" "$LIB/$to"
done
cp -L "$T/bin/node" "$LIB/libnode.so"
chmod u+w "$LIB/libnode.so"
rename_needed "$LIB/libnode.so"

# Nothing may still ask for a Termux name (or Termux's folder).
for f in "$LIB"/*.so; do
  if readelf -d "$f" | grep -E "NEEDED|RUNPATH|RPATH" | grep -qE "\.so\.[0-9]|com\.termux"; then
    echo "still a Termux name in $f:"; readelf -d "$f" | grep -E "NEEDED|RUNPATH"; exit 1
  fi
done

echo "npm: argon2 $ARGON2, pglite $PGLITE"
(cd "$W" && npm pack -s "@electric-sql/pglite@$PGLITE" >/dev/null)
curl -fsSL "$ARGON2_URL" -o "$LIB/libkargon2.so"
echo "$ARGON2_SHA256  $LIB/libkargon2.so" | sha256sum -c -
tar -C "$W" -xzf "$W"/electric-sql-pglite-*.tgz
# PGlite as Kimem uses it: Node, no extensions, no source maps or types.
(cd "$W/package" && rm -rf dist/*.tar.gz dist/*.map dist/**/*.map dist/*.d.ts dist/*.d.cts dist/**/*.d.ts dist/**/*.d.cts dist/*.cjs dist/contrib)
mv "$W/package" "$W/rt/pglite"
chmod 755 "$LIB"/*.so

cat > "$W/rt/VERSION" <<EOF
$TAG
node $(echo "$PKGS" | awk '$1=="nodejs-lts"{print $2}') (Termux)
argon2 $ARGON2 built for ARMv8.0 (release argon2-2.2.2-armv8a), pglite $PGLITE
EOF
tar -C "$W/rt" -czf "$OUT/kimem-runtime-$TAG.tar.gz" .
echo "made $OUT/kimem-runtime-$TAG.tar.gz ($(du -h "$OUT/kimem-runtime-$TAG.tar.gz" | cut -f1))"
