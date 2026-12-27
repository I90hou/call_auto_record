#!/system/bin/sh
# 定时清理：删除超过 KEEP_DAYS 天的录音，星标文件跳过；KEEP_DAYS=0 不清理
BB=/data/adb/ksu/bin/busybox
DATA=/data/adb/call_auto_record
REC_ROOT=/data/media/0/Record
CONF="$DATA/config.conf"
STARRED="$DATA/starred.list"
LOG="$DATA/daemon.log"

[ -x "$BB" ] || BB=busybox

log_msg() {
    printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*" >> "$LOG"
}

cfg_get() {
    key="$1"; def="$2"
    val=$(awk -F= -v k="$key" '$1==k {sub(/^[^=]*=/,""); print; exit}' "$CONF" 2>/dev/null | sed 's/^[ \t\r]*//; s/[ \t\r]*$//')
    [ -n "$val" ] || val="$def"
    printf '%s' "$val"
}

keep=$(cfg_get KEEP_DAYS 30)
case "$keep" in ''|*[!0-9]*) keep=30 ;; esac

now=$(date +%s)
date +%s > "$DATA/.last_clean"

# 清理异常中断遗留的去电暂存文件（超过 2 天）
if [ -d "$REC_ROOT/.pending" ]; then
    for pf in "$REC_ROOT/.pending"/*; do
        [ -f "$pf" ] || continue
        pmt=$($BB stat -c %Y "$pf" 2>/dev/null)
        case "$pmt" in ''|*[!0-9]*) continue ;; esac
        if [ $((now - pmt)) -ge 172800 ]; then
            rm -f "$pf"
        fi
    done
    rmdir "$REC_ROOT/.pending" 2>/dev/null
fi

if [ "$keep" -le 0 ]; then
    log_msg "清理跳过（KEEP_DAYS=0，不自动清理）"
    exit 0
fi

[ -d "$REC_ROOT" ] || { log_msg "清理跳过（录音目录不存在）"; exit 0; }

cutoff=$((keep * 86400))
tmp="$DATA/.clean_tmp"
: > "$tmp"
count=0

for f in "$REC_ROOT"/*/*.m4a "$REC_ROOT"/*/*.amr "$REC_ROOT"/*/*.3gp; do
    [ -f "$f" ] || continue
    rel=${f#$REC_ROOT/}
    mt=$($BB stat -c %Y "$f" 2>/dev/null)
    case "$mt" in ''|*[!0-9]*) continue ;; esac
    if [ $((now - mt)) -lt "$cutoff" ]; then continue; fi
    if [ -f "$STARRED" ] && grep -Fxq "$rel" "$STARRED"; then continue; fi
    rm -f "$f" && { echo "$rel" >> "$tmp"; count=$((count + 1)); }
done

# 删除空文件夹（不删除 Record 根目录）
for d in "$REC_ROOT"/*; do
    [ -d "$d" ] || continue
    if [ -z "$(ls -A "$d" 2>/dev/null)" ]; then
        rmdir "$d" 2>/dev/null
    fi
done

rm -f "$tmp"
log_msg "定时清理完成：删除 $count 个文件（保留 $keep 天，星标文件跳过）"
exit 0
