#!/bin/sh
# import-sdk.sh <linphone-sdk build-android dir> <version, e.g. 5.5.46-an1>
# Copies the release AAR of a self-built linphone-sdk (with an-tunnel) into sdk-maven/ under its own
# version, so the app never resolves the linphone.org SDK (which has no tunnel) by accident.
# Then set linphone = "<version>" in gradle/libs.versions.toml.
set -e
B=$1; V=$2
[ -n "$B" ] && [ -n "$V" ] || { echo "usage: $0 build-android-dir version" >&2; exit 2; }
SRC=$(ls -d "$B"/maven_repository/org/linphone/linphone-sdk-android/*/ | head -1)
OV=$(basename "$SRC")
DST=$(dirname "$0")/../sdk-maven/org/linphone/linphone-sdk-android
mkdir -p "$DST/$V"
cp "$SRC/linphone-sdk-android-$OV.aar" "$DST/$V/linphone-sdk-android-$V.aar"
sed "s#<version>$OV</version>#<version>$V</version>#" "$SRC/linphone-sdk-android-$OV.pom" > "$DST/$V/linphone-sdk-android-$V.pom"
grep -q "<version>$V</version>" "$DST/$V/linphone-sdk-android-$V.pom"
for f in "$DST/$V"/*.aar "$DST/$V"/*.pom; do sha256sum "$f" | cut -d' ' -f1 > "$f.sha256"; done
VERS=$(ls "$DST" | grep -v '\.xml' | sort -V)
{
	echo '<?xml version="1.0" encoding="UTF-8"?>'
	echo '<metadata><groupId>org.linphone</groupId><artifactId>linphone-sdk-android</artifactId><versioning>'
	echo "<latest>$V</latest><release>$V</release><versions>"
	for v in $VERS; do echo "<version>$v</version>"; done
	echo '</versions></versioning></metadata>'
} > "$DST/maven-metadata.xml"
unzip -l "$DST/$V/linphone-sdk-android-$V.aar" | grep "liblinphone.so"
echo "imported $OV as $V"
