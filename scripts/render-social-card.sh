#!/usr/bin/env bash
# Renders scripts/social-card.html to site/social-card.png with headless Chrome.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
chrome="${CHROME:-/Applications/Google Chrome.app/Contents/MacOS/Google Chrome}"
"$chrome" --headless=new --disable-gpu --hide-scrollbars \
  --window-size=1200,630 --force-device-scale-factor=1 \
  --screenshot="$root/site/social-card.png" "file://$root/scripts/social-card.html"
