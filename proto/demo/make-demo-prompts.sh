#!/bin/bash
# Makes the demo console's prompts (src/main/webapp/prompts/) with sherpa-onnx and the Piper voice
# en_US-libritts_r-medium, speaker 832. The voice is licensed CC BY 4.0, so these files ship with the
# attribution in README.md. The player's console features play them (its demoPrompts setting).
#   ./make-demo-prompts.sh <dir holding en_US-libritts_r-medium.onnx> [out dir]
set -e
M=${1:?usage: make-demo-prompts.sh <voice dir> [out dir]}
OUT=${2:-$(dirname "$0")/src/main/webapp/prompts}
mkdir -p "$OUT"
gen() {
  sherpa-onnx-offline-tts --vits-model="$M/en_US-libritts_r-medium.onnx" --vits-tokens="$M/tokens.txt" \
    --vits-data-dir="$M/espeak-ng-data" --sid=832 --output-filename="$OUT/$1.wav" "$2" >/dev/null 2>&1
}
gen play "This prompt is played by standard JSR 309 code. The media server fetched it over the web and is streaming it to your phone, and the same code would run on any compliant media server. Press any key and the prompt stops at once. That is barge-in, a runtime control the standard defines. If you let it play, it simply ends here."
gen digits "Key in up to four digits. Press pound to finish early."
gen entered "You entered"
gen nothing "I did not hear any digits."
gen record "After this message, say a few words. Press any key when you are done."
gen playback "Here is your recording."
n=0
for w in zero one two three four five six seven eight nine; do gen digit-$n "$w"; n=$((n+1)); done
ls "$OUT"
