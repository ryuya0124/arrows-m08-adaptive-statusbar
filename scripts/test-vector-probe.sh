#!/usr/bin/env bash
# 端末や権限昇格を使わず、仮の proc と実ファイルの inode・ハッシュで共通検査を確認する。
set -eu
probe="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/res/raw/vector_probe.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
mkdir -p proc/sys/kernel/random proc/808/{fd,fdinfo} data/adb/modules/zygisk_vector/bin apex/com.android.art@123/bin
echo d53997e5-b24c-4c26-b9ec-33692c81d751 > proc/sys/kernel/random/boot_id
echo "808 (test name) S $(printf '0 %.0s' {1..18})912 0" > proc/808/stat
art=apex/com.android.art@123/bin/dex2oat64
wrapper=data/adb/modules/zygisk_vector/bin/dex2oat64
echo original > "$art"
echo wrapper > "$wrapper"
cat > inspect.sh <<'SH'
id() { echo 0; }
pidof() { echo 808; }
getprop() {
    case "$1" in
        sys.system_server.start_count) echo 2 ;;
        sys.system_server.start_elapsed) echo 8100 ;;
        *) return 1 ;;
    esac
}
if [ "$(uname)" = Darwin ]; then
    stat() { command stat -Lf '%d:%i:%z' "$3"; }
fi
if ! command -v sha256sum >/dev/null; then
    sha256sum() { shasum -a 256 "$1"; }
fi
SH
sed 's|/proc/|./proc/|g; s|/apex/|./apex/|g; s|/data/|./data/|g' "$probe" >> inspect.sh
attach() {
    ln -sf "$PWD/$2" "proc/808/fd/$1"
    echo 'mnt_id: 33' > "proc/808/fdinfo/$1"
}
expect() {
    result=$(sh inspect.sh) && code=0 || code=$?
    if [[ $code != "$1" || ${result%% *} != "$2" ]]; then
        echo "失敗: 期待値 $1 $2, 実測 $code $result" >&2
        exit 1
    fi
    echo "$result"
}
ln -s /dev/null proc/808/fd/0
expect 1 UNKNOWN
attach 37 "$art"
expect 0 HEALTHY
attach 109 "$wrapper"
expect 2 CONTAMINATED
attach 109 "$art"
expect 0 HEALTHY
mkdir copy
cp "$art" copy/dex2oat64
attach 37 copy/dex2oat64
expect 1 UNKNOWN
attach 37 "$art"
echo 'mnt_id: invalid' > proc/808/fdinfo/37
expect 1 UNKNOWN
attach 37 "$art"
# 初回列挙後に開始時刻だけを変え、同一 PID の再利用を再現する。
sed 's/after=$(descriptors)/sed "s\/912\/913\/" proc\/808\/stat > next; mv next proc\/808\/stat; after=$(descriptors)/' inspect.sh > changed.sh
mv changed.sh inspect.sh
expect 1 UNKNOWN
