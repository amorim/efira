#!/bin/sh
# Builds standalone static Linux binaries of efira-diagd for wireless/TCP use on rooted Qualcomm hotspots & routers
# (e.g. MDM9650 / SDX20 / SDX55 / SDX62 / SDX75 Linux devices with /dev/diag or diag-router).
#
#   ./build-remote.sh [out dir]        (default: ./out)
#
# On the target device (as root):
#   chmod +x efira-diagd-linux-armv7
#   ./efira-diagd-linux-armv7 -tcp 43555
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/out}"
mkdir -p "$out"

built=0

if command -v arm-linux-gnueabi-gcc >/dev/null 2>&1; then
  arm-linux-gnueabi-gcc -O2 -D_GNU_SOURCE -DEFIRA_NO_LIBDIAG -DEFIRA_WITH_QMI -DEFIRA_QMI_EMBED -static \
    -Wall -Wextra -Wno-format-truncation \
    -o "$out/efira-diagd-linux-armv7" "$here/efira-diagd.c" "$here/efira-qmid.c" -lm -lpthread
  if command -v arm-linux-gnueabi-strip >/dev/null 2>&1; then
    arm-linux-gnueabi-strip "$out/efira-diagd-linux-armv7"
  fi
  ls -lh "$out/efira-diagd-linux-armv7" >&2
  built=1
fi

if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
  aarch64-linux-gnu-gcc -O2 -D_GNU_SOURCE -DEFIRA_NO_LIBDIAG -DEFIRA_WITH_QMI -DEFIRA_QMI_EMBED -static \
    -Wall -Wextra -Wno-format-truncation \
    -o "$out/efira-diagd-linux-arm64" "$here/efira-diagd.c" "$here/efira-qmid.c" -lm -lpthread
  if command -v aarch64-linux-gnu-strip >/dev/null 2>&1; then
    aarch64-linux-gnu-strip "$out/efira-diagd-linux-arm64"
  fi
  ls -lh "$out/efira-diagd-linux-arm64" >&2
  built=1
fi

if [ "$built" -eq 0 ]; then
  echo "No Linux ARM cross-compiler found (install gcc-arm-linux-gnueabi and/or gcc-aarch64-linux-gnu)" >&2
  exit 1
fi
