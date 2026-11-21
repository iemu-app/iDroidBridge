#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CONFIG=$REPO_ROOT/config/idroid.config
CACHE=$REPO_ROOT/.build/kconfig
LINUX=${IDROID_LINUX_SOURCE:-}
MODE=menuconfig

fail() {
	printf 'menuconfig: %s\n' "$*" >&2
	exit 1
}

usage() {
	cat <<'EOF'
Usage: tools/menuconfig.sh [--olddefconfig] [--linux PATH]

Edits config/idroid.config, what goes into an iDroid image, with the Linux
kernel's menuconfig over Kconfig (docs/build-config.md). --olddefconfig instead
brings the configuration up to date with Kconfig without asking: options added
since take their defaults.

The kconfig tools are built once from a Linux source tree into .build/kconfig:
--linux PATH, or IDROID_LINUX_SOURCE, or the tree the Kernarium checkout beside
this repository builds its kernel from (kernel/mainline-6.18/source-location.conf).
Building them takes GNU make 4 or later, a C compiler, flex, bison and ncurses.
Afterwards tools/idroid-config.py check reads the result.
EOF
}

while [ "$#" -gt 0 ]; do
	case "$1" in
	--olddefconfig) MODE=olddefconfig; shift ;;
	--linux)
		[ "$#" -ge 2 ] || fail "--linux requires a path"
		LINUX=$2
		shift 2
		;;
	-h|--help) usage; exit 0 ;;
	*) fail "unknown option: $1" ;;
	esac
done

if [ -z "$LINUX" ]; then
	location=$(dirname -- "$REPO_ROOT")/kernarium/kernel/mainline-6.18/source-location.conf
	if [ -f "$location" ]; then
		LINUX=$(sed -n 's/^[A-Z_]*SOURCE[A-Z_]*=//p' "$location" | head -n 1 | tr -d '"'"'")
	fi
fi
[ -n "$LINUX" ] && [ -f "$LINUX/scripts/kconfig/Makefile" ] ||
	fail "no Linux source tree: pass --linux PATH or set IDROID_LINUX_SOURCE"

GNU_MAKE=
for candidate in gmake make; do
	if command -v "$candidate" >/dev/null && "$candidate" --version 2>/dev/null |
		awk 'NR == 1 { split($3, v, "."); exit !(v[1] >= 4) }'; then
		GNU_MAKE=$candidate
		break
	fi
done
[ -n "$GNU_MAKE" ] || fail "GNU make 4 or later is needed (Homebrew: brew install make)"

# Homebrew's ncurses, where there is one, for mconf's dialogs.
if [ -d /opt/homebrew/opt/ncurses/lib/pkgconfig ]; then
	export PKG_CONFIG_PATH=/opt/homebrew/opt/ncurses/lib/pkgconfig${PKG_CONFIG_PATH:+:$PKG_CONFIG_PATH}
fi

mkdir -p "$CACHE"
target=build_menuconfig
program=mconf
if [ "$MODE" = olddefconfig ]; then
	target=build_config
	program=conf
fi
if [ ! -x "$CACHE/scripts/kconfig/$program" ]; then
	"$GNU_MAKE" -s -C "$LINUX" O="$CACHE" HOSTCC="${HOSTCC:-cc}" "$target" ||
		fail "could not build kconfig's $program from $LINUX"
fi

cd "$REPO_ROOT"
export KCONFIG_CONFIG=config/idroid.config
# kconfig also writes the C header, Make and Rust forms of the configuration
# and a tree of dependency stamps, which the build does not use.
export KCONFIG_AUTOCONFIG=$CACHE/out/include/config/auto.conf
export KCONFIG_AUTOHEADER=$CACHE/out/include/generated/autoconf.h
export KCONFIG_RUSTCCFG=$CACHE/out/include/generated/rustc_cfg
mkdir -p "$CACHE/out/include/config" "$CACHE/out/include/generated"
if [ "$MODE" = olddefconfig ]; then
	"$CACHE/scripts/kconfig/conf" --olddefconfig Kconfig
else
	"$CACHE/scripts/kconfig/mconf" Kconfig
fi
rm -f config/idroid.config.old
python3 tools/idroid-config.py check
