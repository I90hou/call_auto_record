#!/system/bin/sh
MODDIR=${0%/*}
sh "$MODDIR/bin/call_record.sh" stop >/dev/null 2>&1
# 清理运行数据（/sdcard/Record 中用户录音保留）
rm -rf /data/adb/call_auto_record
rm -rf "$MODDIR"
