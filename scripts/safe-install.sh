#!/usr/bin/env bash
set -eu
if [[ $# != 3 || $1 != -s || -z $2 || ! -f $3 ]]; then
    echo "使い方: $0 -s <serial> <apk>" >&2
    exit 64
fi
serial=$2
apk=$3
probe="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/res/raw/vector_probe.sh"
# 通信失敗、余分な出力、端末側の検査失敗はいずれも導入中止とする。
result=$(adb -s "$serial" shell -T su -c sh < "$probe") && status=0 || status=$?
healthy='^HEALTHY [0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12} [1-9][0-9]* [1-9][0-9]* [0-9]+ [0-9]+$'
if [[ $status == 0 && $result =~ $healthy ]]; then
    echo "HEALTHY: 保持FDはすべてバージョン付きART APEXと一致しました。"
    exec adb -s "$serial" install -r "$apk"
fi
case "$result" in
    CONTAMINATED*) echo "CONTAMINATED: vectord がラッパーを保持しています。導入を中止します。端末を完全再起動してください。" >&2 ;;
    UNKNOWN\ *)
        case "${result#UNKNOWN }" in
            root) reason="root 権限を取得できません" ;;
            generation|changed_generation) reason="vectord またはシステムの起動世代を確定できません" ;;
            wrapper|changed_wrapper) reason="ラッパーの同一性を確認できません" ;;
            descriptors|changed_fd) reason="保持FDを安定して読み取れません" ;;
            missing_fd) reason="dex2oat64 の保持FDがありません" ;;
            apex|non_art_fd) reason="純正 ART との一致を確認できません" ;;
            *) reason="検査結果が不正です" ;;
        esac
        echo "UNKNOWN: $reason。導入を中止します。" >&2 ;;
    *) echo "UNKNOWN: 端末との通信またはroot検査に失敗しました。導入を中止します。" >&2 ;;
esac
exit 1
