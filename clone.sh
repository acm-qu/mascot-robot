#!/usr/bin/env sh
# Clones both halves of the mascot robot next to this script:
#
#   hardware/   the ESP32 firmware  (github.com/acm-qu/mascot-robot-hardware)
#   software/   the Android face app (github.com/acm-qu/mascot-robot-software)
#
# Safe to re-run: a half that is already cloned is left alone.
set -eu
cd "$(dirname "$0")"

clone() {
  dir="$1"; url="$2"
  if [ -d "$dir/.git" ]; then
    echo "$dir/ already cloned, skipping"
  else
    git clone "$url" "$dir"
  fi
}

clone hardware https://github.com/acm-qu/mascot-robot-hardware.git
clone software https://github.com/acm-qu/mascot-robot-software.git

echo
echo "Done. Next:"
echo "  hardware/  open hardware/wheel-control/wheel-control.ino in the Arduino IDE"
echo "  software/  open software/ in Android Studio and add GEMINI_API_KEY to software/local.properties"
