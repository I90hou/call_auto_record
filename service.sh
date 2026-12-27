#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "/data/adb/modules/call_auto_record" ] || MODDIR=/data/adb/modules/call_auto_record

# 等待开机完成
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 150 ]; do
    sleep 2
    i=$((i + 1))
done
sleep 3

# 模块被禁用时不启动
[ -f "$MODDIR/disable" ] && exit 0

sh "$MODDIR/bin/call_record.sh" start >/dev/null 2>&1
