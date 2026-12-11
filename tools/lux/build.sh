#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
module_dir=$(go list -m -f '{{.Dir}}' github.com/iawia002/lux)
if [[ -z $module_dir ]]; then
    go mod download github.com/iawia002/lux
    module_dir=$(go list -m -f '{{.Dir}}' github.com/iawia002/lux)
fi

# Lux 0.24.1 disables certificate verification by default. Restore TLS validation
# in a temporary dependency copy. The helper uses Android's root certificates.
cp -R "$module_dir" "$scratch/lux"
chmod -R u+w "$scratch/lux"
python3 - "$scratch/lux" <<'PY'
from pathlib import Path
import re
import sys

lux = Path(sys.argv[1])
source = lux / "request/request.go"
text = source.read_text()
original = "InsecureSkipVerify: true"
assert text.count(original) == 1
text = text.replace(original, "MinVersion: tls.VersionTLS12")

# The helper only resolves URLs. Dowku checks the CDN during its real transfer.
# A file-size probe may fail even when the media can be downloaded with ranges.
text, count = re.subn(
    r"(?ms)^func Size\(url, refer string\) \(int64, error\) \{.*?^\}",
    "func Size(url, refer string) (int64, error) { return 0, nil }",
    text,
)
assert count == 1 and 'strconv.' not in text
source.write_text(text.replace('\t"strconv"\n', ""))

source = lux / "extractors/types.go"
text = source.read_text()
original = "type Part struct {"
assert text.count(original) == 1
source.write_text(text.replace(original, original + '\n\tBackupURLs []string `json:"backup_urls,omitempty"`'))

source = lux / "extractors/bilibili/types.go"
text = source.read_text()
original = 'type dashStream struct {'
assert text.count(original) == 1
source.write_text(text.replace(original, original + '''
    Height int `json:"height"`
    BackupURLs []string `json:"backupUrl"`'''))

source = lux / "extractors/bilibili/bilibili.go"
text = source.read_text()
original = 'Quality: fmt.Sprintf("%s %s", qualityString[stream.ID], stream.Codecs),'
assert text.count(original) == 1
text = text.replace(original, 'Quality: quality,')
original = 'id := fmt.Sprintf("%d-%d", stream.ID, stream.Codecid)'
assert text.count(original) == 1
text = text.replace(original, '''quality := qualityString[stream.ID]
        if stream.Height > 0 {
            quality = fmt.Sprintf("%dp", stream.Height)
            if stream.ID == 74 || stream.ID == 116 {
                quality += "60"
            }
        }
        ''' + original)
text = text.replace("audios := map[int]string{}", "audios := map[int]dashStream{}")
text = text.replace("audios[stream.ID] = stream.BaseURL", "audios[stream.ID] = stream")
text = text.replace("request.Size(audios[audioID], referer)", "request.Size(audios[audioID].BaseURL, referer)")
text = text.replace("URL:  audios[audioID],", "URL: audios[audioID].BaseURL, BackupURLs: audios[audioID].BackupURLs,")
text = text.replace("URL:  stream.BaseURL,", "URL: stream.BaseURL, BackupURLs: stream.BackupURLs,")
# Subtitle metadata is outside the helper's output contract.
source.write_text(text.replace('\t\t\t"subtitle": getSubTitleCaptionPart(options.aid, options.cid),\n', ""))
PY
cp go.mod "$scratch/build.mod"
cp go.sum "$scratch/build.sum"
go mod edit -modfile "$scratch/build.mod" -replace "github.com/iawia002/lux=$scratch/lux"

build_target() {
    local target=$1 abi arch output
    abi=${target%%:*}
    arch=${target##*:}
    output="../../app/src/main/jniLibs/$abi"
    mkdir -p "$output"
    # Static executables ship via the Android native library directory.
    GOOS=linux GOARCH="$arch" GOARM=7 CGO_ENABLED=0 go build -p 4 -modfile "$scratch/build.mod" \
        -mod=readonly -trimpath -ldflags '-s -w -buildid=' -o "$output/libdowku_lux.so" .
}

jobs=()
for target in arm64-v8a:arm64 armeabi-v7a:arm x86:386 x86_64:amd64; do
    build_target "$target" &
    jobs+=("$!")
done
failed=0
for job in "${jobs[@]}"; do
    wait "$job" || failed=1
done
if (( failed )); then exit 1; fi

licenses=../../app/src/main/assets/licenses/Lux-LICENSES.txt
{
    printf 'Go runtime\n\n'
    cat "$(go env GOROOT)/LICENSE"
    CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go list -mod=readonly -deps \
        -f '{{with .Module}}{{if not .Main}}{{.Path}}|{{.Dir}}{{end}}{{end}}' . |
        sort -u |
        while IFS='|' read -r module directory; do
            if [[ -z $module ]]; then continue; fi
            for name in LICENSE LICENSE.md LICENSE.txt COPYING NOTICE PATENTS; do
                if [[ -f $directory/$name ]]; then
                    printf '\n\n%s — %s\n\n' "$module" "$name"
                    cat "$directory/$name"
                fi
            done
        done
} > "$licenses"
