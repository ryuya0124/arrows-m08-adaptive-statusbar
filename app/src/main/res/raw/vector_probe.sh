#!/system/bin/sh
# 管理画面と導入直前の検査で同じ判定を使う。標準出力は判定結果の一行だけにする。
unknown() {
    echo "UNKNOWN $1"
    exit 1
}

decimal() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
}

generation() {
    boot=$(cat /proc/sys/kernel/random/boot_id) || return 1
    case "$boot" in ''|*[!0-9a-f-]*) return 1 ;; esac
    [ "${#boot}" = 36 ] || return 1
    case "$boot" in ????????-????-????-????-????????????) ;; *) return 1 ;; esac
    pid=$(pidof vectord) && decimal "$pid" && [ "$pid" -gt 0 ] || return 1
    line=$(cat "/proc/$pid/stat") || return 1
    # プロセス名に空白や閉じ括弧が含まれても、末尾の括弧から数えると第22列は20番目。
    set -- ${line##*) }
    ticks=${20}
    decimal "$ticks" && [ "$ticks" -gt 0 ] || return 1
    count=$(getprop sys.system_server.start_count) && decimal "$count" || return 1
    elapsed=$(getprop sys.system_server.start_elapsed) && decimal "$elapsed" || return 1
    echo "$boot $pid $ticks $count $elapsed"
}

fingerprint() {
    meta=$(stat -Lc '%d:%i:%s' "$1") || return 1
    case "$meta" in ''|*[!0-9:]*|*:*:*:*|*:*:0) return 1 ;; esac
    case "$meta" in ?*:?*:?*) ;; *) return 1 ;; esac
    sum=$(sha256sum "$1") || return 1
    hash=${sum%% *}
    case "$hash" in *[!0-9a-f]*) return 1 ;; esac
    [ "${#hash}" = 64 ] && [ "$meta" = "$(stat -Lc '%d:%i:%s' "$1")" ] || return 1
    echo "$meta:$hash"
}

descriptors() {
    for fd in /proc/"$daemon"/fd/*; do
        target=$(readlink "$fd") || return 1
        case "$target" in
            */dex2oat64|*/'dex2oat64 (deleted)') ;;
            *) continue ;;
        esac
        number=${fd##*/}
        mount=$(awk '$1=="mnt_id:" {print $2}' "/proc/$daemon/fdinfo/$number") || return 1
        decimal "$mount" || return 1
        signature=$(fingerprint "$fd") || return 1
        echo "$number:$mount:$signature"
    done
}

inspect() {
    [ "$(id -u)" = 0 ] || unknown root
    before=$(generation) || unknown generation
    set -- $before
    daemon=$2
    wrapper=$(fingerprint /data/adb/modules/zygisk_vector/bin/dex2oat64) || unknown wrapper
    held=$(descriptors) || unknown descriptors
    [ -n "$held" ] || unknown missing_fd

    # 純正とラッパーを両方保持している場合も、ラッパーを優先して汚染とする。
    verdict=HEALTHY
    for entry in $held; do
        signature=${entry#*:*:}
        if [ "$signature" = "$wrapper" ]; then
            verdict=CONTAMINATED
            break
        fi
    done
    if [ "$verdict" = HEALTHY ]; then
        for entry in $held; do
            signature=${entry#*:*:}
            matched=false
            for art in /apex/com.android.art@*/bin/dex2oat64; do
                version=${art#*@}
                decimal "${version%%/*}" || unknown apex
                original=$(fingerprint "$art") || unknown apex
                if [ "$signature" = "$original" ]; then matched=true; fi
            done
            "$matched" || unknown non_art_fd
        done
    fi
    # 同じ番号の再利用やマウントの差し替え、検査途中の世代交代も成功扱いしない。
    after=$(descriptors) && [ "$held" = "$after" ] || unknown changed_fd
    [ "$wrapper" = "$(fingerprint /data/adb/modules/zygisk_vector/bin/dex2oat64)" ] || unknown changed_wrapper
    [ "$before" = "$(generation)" ] || unknown changed_generation
    echo "$verdict $before"
    [ "$verdict" = HEALTHY ] || exit 2
}

inspect
