#!/usr/bin/env sh
set -eu
npm run build
rm -rf app/src/main/assets
mkdir -p app/src/main/assets
cp -R dist/. app/src/main/assets/
echo 'Web UI copied to app/src/main/assets.'
