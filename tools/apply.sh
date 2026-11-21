#!/bin/bash
# SPDX-License-Identifier: GPL-2.0-or-later
#
# Applies this repository to a prepared LineageOS Repo workspace, after
# Kernarium's own step (android/lineage-24/build/apply-aosp-patches.sh):
# each patch series onto its project, then the overlay to vendor/idroid.
set -euo pipefail

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
AOSP_SOURCE=
# Prebuilt applications the repository names by digest and does not hold.
PREBUILTS=$(dirname -- "$REPO_ROOT")/prebuilts

fail() { printf 'apply: %s\n' "$*" >&2; exit 1; }

usage() {
	cat <<'EOF'
Usage: tools/apply.sh --aosp-source ABSOLUTE_PATH

Applies patches/<name>/ (the project path is in its "project" file, the order
in its "series" file) with git am, skipping a series whose last patch is
already in the project's history, then synchronizes overlay/ to
vendor/idroid exactly. Each overlay package's prebuilts.lock names the APKs
it takes from the prebuilts directory (--prebuilts, by default "prebuilts"
beside this repository) by SHA-256; they are checked and copied in, with
their arm64 and arm native libraries extracted under lib/.
EOF
}

while [ "$#" -gt 0 ]; do
	case "$1" in
	--aosp-source)
		[ "$#" -ge 2 ] || fail "--aosp-source requires a path"
		AOSP_SOURCE=$2
		shift 2
		;;
	--prebuilts)
		[ "$#" -ge 2 ] || fail "--prebuilts requires a path"
		PREBUILTS=$2
		shift 2
		;;
	-h|--help) usage; exit 0 ;;
	*) fail "unknown option: $1" ;;
	esac
done

[ -n "$AOSP_SOURCE" ] || fail "--aosp-source is required"
case "$AOSP_SOURCE" in /*) ;; *) fail "--aosp-source must be absolute" ;; esac
[ -d "$AOSP_SOURCE/.repo/manifests" ] || fail "not a Repo workspace: $AOSP_SOURCE"
command -v rsync >/dev/null || fail "rsync is not available"

subject_of() {
	sed -n '/^Subject: /{s/^Subject: \(\[PATCH[^]]*\] \)\{0,1\}//p;q;}' "$1"
}

for dir in "$REPO_ROOT"/patches/*/; do
	[ -f "$dir/series" ] || continue
	name=$(basename "$dir")
	[ -f "$dir/project" ] || fail "$name has no project file"
	project=$(tr -d '[:space:]' < "$dir/project")
	checkout="$AOSP_SOURCE/$project"
	[ -d "$checkout/.git" ] || [ -f "$checkout/.git" ] || fail "$name: $project is not a checkout"
	last=$(grep -v '^[[:space:]]*\(#\|$\)' "$dir/series" | tail -n 1)
	[ -n "$last" ] || continue
	if git -C "$checkout" log -n 500 --format=%s | grep -qxF "$(subject_of "$dir/$last")"; then
		printf 'apply: %s already applied\n' "$name"
		continue
	fi
	grep -v '^[[:space:]]*\(#\|$\)' "$dir/series" | while read -r patch; do
		git -C "$checkout" am --keep-cr --quiet "$dir/$patch" ||
			{ git -C "$checkout" am --abort || true; fail "$name: $patch does not apply"; }
	done
	printf 'apply: %s applied to %s\n' "$name" "$project"
done

python3 "$REPO_ROOT/tools/check-privapp-allowlist.py" --aosp-source "$AOSP_SOURCE" ||
	fail "a privileged permission is not allowlisted"

mkdir -p "$AOSP_SOURCE/vendor/idroid"
rsync -a --delete --checksum --exclude README.md \
	"$REPO_ROOT/overlay/" "$AOSP_SOURCE/vendor/idroid/"
for lock in "$REPO_ROOT"/overlay/packages/*/prebuilts.lock; do
	[ -f "$lock" ] || continue
	package=$(basename "$(dirname "$lock")")
	target="$AOSP_SOURCE/vendor/idroid/packages/$package"
	grep -v '^[[:space:]]*\(#\|$\)' "$lock" | while read -r file digest name; do
		source="$PREBUILTS/$file"
		[ -f "$source" ] || fail "$package: $source is missing"
		actual=$(sha256sum "$source" | cut -d' ' -f1)
		[ "$actual" = "$digest" ] || fail "$package: $file has SHA-256 $actual, not $digest"
		cp "$source" "$target/$name"
		for abi in arm64-v8a:arm64 armeabi-v7a:arm; do
			if unzip -Z1 "$source" "lib/${abi%%:*}/*.so" >/dev/null 2>&1; then
				mkdir -p "$target/lib/${abi##*:}"
				unzip -q -o -j "$source" "lib/${abi%%:*}/*.so" -d "$target/lib/${abi##*:}"
			fi
		done
	done
	printf 'apply: %s prebuilts checked and staged\n' "$package"
done

# The image names the revision of this repository it was built from, the
# companion of the release's own provenance, for the source it corresponds to.
revision=$(git -C "$REPO_ROOT" rev-parse HEAD)
[ -z "$(git -C "$REPO_ROOT" status --porcelain)" ] || revision="$revision-dirty"
printf '%s\n' "$revision" > "$AOSP_SOURCE/vendor/idroid/config/revision.txt"
printf 'apply: overlay synchronized to vendor/idroid at %s\n' "$revision"
