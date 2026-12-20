#!/usr/bin/env bash
# Robolectric runs any Android runtime jar it finds in its local repository without checking it, so
# CI keeps nothing there but the files pinned in android-all-instrumented.sha512, each matching.
#
#   before-tests  Removes every other file and link, and any runtime that does not match, so that
#                 Robolectric downloads it afresh (checked only against Maven Central's own .sha512
#                 then, not against the pinned values). Never fails the job.
#   before-save   The same, then fails unless every pinned file is present and matches.
set -euo pipefail

mode="${1:?before-tests or before-save}"
manifest="$(cd "$(dirname "$0")" && pwd)/android-all-instrumented.sha512"
runtimes="$HOME/.m2/repository/org/robolectric/android-all-instrumented"

declare -A pinned=()
while read -r sum path; do
  case "$path" in
    "" | /* | *..* ) echo "::error::Unsafe path in $manifest: '$path'"; exit 1 ;;
  esac
  pinned["$path"]="$sum"
done < "$manifest"

if [ -L "$runtimes" ]; then
  echo "::warning::$runtimes is a symbolic link; removing the link."
  rm -f -- "$runtimes"
fi

invalid=()
if [ -d "$runtimes" ]; then
  # Anything not pinned goes, links and unexpected jars included; directories are pruned after.
  while IFS= read -r -d '' entry; do
    relative="${entry#"$runtimes"/}"
    if [ -L "$entry" ] || [ ! -f "$entry" ] || [ -z "${pinned[$relative]+set}" ]; then
      echo "Removing unpinned $relative"
      rm -f -- "$entry"
    fi
  done < <(find "$runtimes" -mindepth 1 ! -type d -print0)

  for path in "${!pinned[@]}"; do
    file="$runtimes/$path"
    [ -f "$file" ] || continue
    actual="$(sha512sum -- "$file" | cut -d ' ' -f 1)"
    if [ "$actual" != "${pinned[$path]}" ]; then
      invalid+=("$path")
      # The jar and pom of one runtime are downloaded together, so both go.
      rm -f -- "$runtimes/${path%/*}"/*.jar "$runtimes/${path%/*}"/*.pom
    fi
  done
  find "$runtimes" -mindepth 1 -type d -empty -delete
fi

if [ "${#invalid[@]}" -gt 0 ]; then
  echo "::warning::Robolectric runtimes not matching the pinned SHA-512, removed: ${invalid[*]}"
  if [ "${CACHE_HIT:-}" = "true" ]; then
    # A cache entry cannot be overwritten under the same key; a later run would restore it again.
    echo "::warning::The restored cache entry is invalid. Delete that entry deliberately, or change the pinned manifest and so the key; this workflow never deletes caches."
  fi
fi

missing=()
for path in "${!pinned[@]}"; do
  [ -f "$runtimes/$path" ] || missing+=("$path")
done
echo "Pinned Robolectric files present and matching: $(( ${#pinned[@]} - ${#missing[@]} )) of ${#pinned[@]}"

if [ "$mode" = "before-save" ] && [ "${#missing[@]}" -gt 0 ]; then
  echo "::error::Not caching Robolectric runtimes: after a successful run these pinned files are missing or did not match: ${missing[*]}. Check whether the tests' SDK set or Robolectric's runtime versions changed, and update android-all-instrumented.sha512 from Maven Central's published checksums."
  exit 1
fi
