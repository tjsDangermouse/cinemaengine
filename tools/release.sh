#!/usr/bin/env bash
# Builds a signed release APK for the version in version.properties.
#
#   tools/release.sh            build, check and copy to build/release/ (nothing leaves this machine)
#   tools/release.sh --publish  also tag vX.Y.Z, push the tag and create a DRAFT GitHub release
#                               with the APK and FFmpeg's source attached; you publish the draft on GitHub yourself
#
# Release notes: docs/release-notes/vX.Y.Z.md if it exists, otherwise GitHub's generated notes.
# Needs the release key set up in ~/.gradle/gradle.properties (CINEMAENGINE_* entries, see
# docs/BUILDING.md); the script refuses an APK signed with the debug key.
set -euo pipefail
cd "$(dirname "$0")/.."

publish=false
[[ "${1:-}" == "--publish" ]] && publish=true

version=$(grep -E '^versionName=' version.properties | cut -d= -f2 | tr -d '[:space:]')
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "version.properties: bad versionName '$version'"; exit 1; }
tag="v$version"

if [[ -n "$(git status --porcelain)" ]]; then echo "Uncommitted changes: commit or stash them first."; exit 1; fi
if git rev-parse -q --verify "refs/tags/$tag" >/dev/null; then echo "Tag $tag already exists: raise versionName in version.properties."; exit 1; fi

: "${ANDROID_HOME:=$HOME/Library/Android/sdk}"
export ANDROID_HOME
echo "Building CinemaEngine $version ..."
./gradlew testDebugUnitTest assembleRelease

apk=app/build/outputs/apk/release/app-release.apk
apksigner=$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)
certs=$("$apksigner" verify --print-certs "$apk")
if ! grep -q "certificate DN: CN=CinemaEngine" <<<"$certs"; then
  echo "The APK is not signed with the CinemaEngine release key (debug key used?). Refusing."; exit 1
fi

out=build/release
mkdir -p "$out"
# One fixed name, so the README's .../releases/latest/download/CinemaEngine.apk always gets the
# newest; the release page and Settings > About show the version.
cp "$apk" "$out/CinemaEngine.apk"
(cd "$out" && shasum -a 256 CinemaEngine.apk > CinemaEngine.apk.sha256)
for f in CinemaEngine-MIT.txt THIRD_PARTY.md LGPL-2.1.txt Apache-2.0.txt LLVM-exception.txt Poppins-OFL.txt; do
  unzip -l "$apk" "assets/licences/$f" >/dev/null || { echo "The APK lacks the licence text $f. Refusing."; exit 1; }
done
tools/ffmpeg_source_bundle.sh "$out/CinemaEngine-ffmpeg-source.tar"
echo "Built $out/CinemaEngine.apk ($version)"
cat "$out/CinemaEngine.apk.sha256"

$publish || { echo "Not published (run with --publish to tag and draft the GitHub release)."; exit 0; }

git tag -a "$tag" -m "CinemaEngine $version"
git push origin "$tag"
notes=(--generate-notes)
[[ -f "docs/release-notes/$tag.md" ]] && notes=(--notes-file "docs/release-notes/$tag.md")
gh release create "$tag" --draft --title "CinemaEngine $version" "${notes[@]}" \
  "$out/CinemaEngine.apk" "$out/CinemaEngine.apk.sha256" "$out/CinemaEngine-ffmpeg-source.tar"
echo "Draft release $tag created: review it on GitHub and press Publish."
