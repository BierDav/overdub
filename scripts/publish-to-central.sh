#!/usr/bin/env bash
# Uploads the Maven archive of a release to Maven Central and waits until Central has checked it.
# It is published without another question, and nobody can take it back.
#
#   MAVEN_CENTRAL_USERNAME=… MAVEN_CENTRAL_PASSWORD=… scripts/publish-to-central.sh overdub-maven-1.2.3.zip
#
# The API: https://central.sonatype.org/publish/publish-portal-api/
set -euo pipefail

archive=$1
api=https://central.sonatype.com/api/v1/publisher
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Central keeps its own lists of versions and does not want ours.
cp "$archive" "$work/bundle.zip"
zip --quiet --delete "$work/bundle.zip" '*/maven-metadata.xml*'

# In a file, because every program on this computer can read the arguments of another one.
token=$(printf '%s:%s' "$MAVEN_CENTRAL_USERNAME" "$MAVEN_CENTRAL_PASSWORD" | base64 | tr -d '\n')
printf 'Authorization: Bearer %s\n' "$token" > "$work/header"

request() { curl --silent --show-error --fail-with-body --header "@$work/header" --request POST "$@"; }

name=$(basename "$archive" .zip)
id=$(request --form "bundle=@$work/bundle.zip" "$api/upload?name=$name&publishingType=AUTOMATIC")
echo "Uploaded $name as deployment $id"

while true; do
    status=$(request "$api/status?id=$id")
    state=$(jq --raw-output .deploymentState <<< "$status")
    echo "$state"
    case $state in
        PUBLISHING | PUBLISHED) exit ;;
        PENDING | VALIDATING | VALIDATED) sleep 10 ;;
        *)
            jq . <<< "$status" >&2
            exit 1
            ;;
    esac
done
