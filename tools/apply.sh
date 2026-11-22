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
KERNEL_ARTIFACT=
# Repositories that options copy in (config/options.toml), beside this one.
REPOSITORIES=${IDROID_REPOSITORIES:-$(dirname -- "$REPO_ROOT")}

fail() { printf 'apply: %s\n' "$*" >&2; exit 1; }

usage() {
	cat <<'EOF'
Usage: tools/apply.sh --aosp-source ABSOLUTE_PATH [--kernel-artifact PATH]

Applies patches/<name>/ (the project path is in its "project" file, the order
in its "series" file) with git am, skipping a series whose last patch is
already in the project's history, then synchronizes overlay/ to
vendor/idroid exactly, but for the directories of the options that
config/idroid.config does not choose (tools/idroid-config.py,
docs/build-config.md). It writes the chosen options' part of the product to
vendor/idroid/config/options.mk; --kernel-artifact checks the kernel the image
boots against the options that change it. Each overlay package's
prebuilts.lock names the APKs it takes from the prebuilts directory
(--prebuilts, by default "prebuilts" beside this repository) by SHA-256; they
are checked and copied in.
EOF
}

while [ "$#" -gt 0 ]; do
	case "$1" in
	--aosp-source)
		[ "$#" -ge 2 ] || fail "--aosp-source requires a path"
		AOSP_SOURCE=$2
		shift 2
		;;
	--kernel-artifact)
		[ "$#" -ge 2 ] || fail "--kernel-artifact requires a path"
		KERNEL_ARTIFACT=$2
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

# The options not chosen keep their directories, and their prebuilts, out of
# the tree: an Android.bp naming an APK that is not there stops the build.
excludes=(--exclude README.md)
config=(python3 "$REPO_ROOT/tools/idroid-config.py" --repositories "$REPOSITORIES")
unchosen=$("${config[@]}" overlay-excludes) ||
	fail "config/idroid.config does not check out"
for directory in $unchosen; do
	excludes+=(--exclude "/$directory/")
done
mkdir -p "$AOSP_SOURCE/vendor/idroid"
rsync -a --delete --delete-excluded --checksum "${excludes[@]}" \
	"$REPO_ROOT/overlay/" "$AOSP_SOURCE/vendor/idroid/"
generate=(--aosp-source "$AOSP_SOURCE")
[ -z "$KERNEL_ARTIFACT" ] || generate+=(--kernel-artifact "$KERNEL_ARTIFACT")
"${config[@]}" generate "${generate[@]}" ||
	fail "the configuration does not fit this build"
# The chosen options' repositories, each exactly at its pinned commit
# (pin/repositories.toml); the rsync above removed any earlier copy. The
# files take the time of the copy (tar -m), not git archive's commit time:
# a commit older than an earlier build's outputs would leave those outputs
# current for the build tool.
copied=$("${config[@]}" repositories) || fail "the configuration's repositories do not check out"
while read -r name commit; do
	[ -n "$name" ] || continue
	mkdir -p "$AOSP_SOURCE/vendor/idroid/repositories/$name"
	git -C "$REPOSITORIES/$name" archive "$commit" |
		tar -x -m -C "$AOSP_SOURCE/vendor/idroid/repositories/$name" ||
		fail "$name: commit $commit could not be copied"
	printf 'apply: %s copied at %s\n' "$name" "$commit"
done <<< "$copied"
for lock in "$AOSP_SOURCE"/vendor/idroid/packages/*/prebuilts.lock; do
	[ -f "$lock" ] || continue
	package=$(basename "$(dirname "$lock")")
	target="$AOSP_SOURCE/vendor/idroid/packages/$package"
	grep -v '^[[:space:]]*\(#\|$\)' "$lock" | while read -r file digest name libs; do
		source="$PREBUILTS/$file"
		[ -f "$source" ] || fail "$package: $source is missing"
		actual=$(sha256sum "$source" | cut -d' ' -f1)
		[ "$actual" = "$digest" ] || fail "$package: $file has SHA-256 $actual, not $digest"
		cp "$source" "$target/$name"
		# libs=PARTITION/DIRECTORY: the APK's arm64 libraries, taken out for
		# the application's lib/arm64 there (libraries.mk installs them), for
		# an APK that keeps them compressed and must stay unchanged.
		[ -n "$libs" ] || continue
		case "$libs" in
		libs=*/*) ;;
		*) fail "$package: $libs is not libs=PARTITION/DIRECTORY" ;;
		esac
		destination=${libs#libs=}
		partition=$(printf '%s' "${destination%%/*}" | tr '[:lower:]' '[:upper:]')
		mkdir -p "$target/lib/arm64"
		unzip -q -o -j "$source" 'lib/arm64-v8a/*.so' -d "$target/lib/arm64" ||
			fail "$package: $file has no arm64 libraries"
		{
			printf '# Generated by tools/apply.sh from prebuilts.lock: do not edit.\n'
			printf 'PRODUCT_COPY_FILES +='
			for library in "$target"/lib/arm64/*.so; do
				printf ' \\\n    vendor/idroid/packages/%s/lib/arm64/%s:$(TARGET_COPY_OUT_%s)/%s/lib/arm64/%s' \
					"$package" "${library##*/}" "$partition" "${destination#*/}" "${library##*/}"
			done
			printf '\n'
		} > "$target/libraries.mk"
		# Executable, as the package manager leaves an application's extracted
		# libraries: some are programs the application runs (DuckDuckGo's
		# crash reporter is libcrashpad_handler.so, and the application stops
		# when it cannot start it).
		for library in "$target"/lib/arm64/*.so; do
			printf '[%s/lib/arm64/%s]\nmode: 0755\nuser: AID_ROOT\ngroup: AID_ROOT\ncaps: 0\n\n' \
				"$destination" "${library##*/}"
		done > "$target/config.fs"
	done
	printf 'apply: %s prebuilts checked and staged\n' "$package"
done

# The image names the revision of this repository it was built from, the
# companion of the release's own provenance, for the source it corresponds to.
revision=$(git -C "$REPO_ROOT" rev-parse HEAD)
[ -z "$(git -C "$REPO_ROOT" status --porcelain)" ] || revision="$revision-dirty"
{
	printf '%s\n' "$revision"
	[ -z "$copied" ] || printf '%s\n' "$copied"
} > "$AOSP_SOURCE/vendor/idroid/config/revision.txt"
printf 'apply: overlay synchronized to vendor/idroid at %s\n' "$revision"
