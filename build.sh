#!/bin/sh
# 打包 / 部署脚本：本地打包 zip，可选通过 adb 安装到设备（需 root）
# 用法:
#   ./build.sh                               仅打包 dist/call_auto_record-v1.0.2.zip
#   ADB_DEVICE=<序列号> ./build.sh install   打包并解压安装到设备
set -e
cd "$(dirname "$0")"
MODID=call_auto_record
VER=v1.0.2
ZIP="dist/${MODID}-${VER}.zip"
DEV="${ADB_DEVICE:-}"
ADB="${ADB:-adb}"

mkdir -p dist
rm -f "$ZIP"
zip -qr "$ZIP" module.prop config.conf service.sh action.sh uninstall.sh README.md LICENSE bin webroot src build.sh -x '*.DS_Store' '*/.DS_Store'
echo "已生成 $ZIP"
ls -l "$ZIP"

if [ "${1:-}" = "install" ]; then
  if [ -z "$DEV" ]; then
    echo "请先设置 ADB_DEVICE 环境变量指定设备序列号" >&2
    exit 1
  fi
  echo "推送并安装到设备 ($DEV) ..."
  "$ADB" -s "$DEV" push "$ZIP" "/data/local/tmp/${MODID}-${VER}.zip"
  "$ADB" -s "$DEV" shell "su -c '
    set -e
    rm -rf /data/adb/modules/${MODID}.new
    mkdir -p /data/adb/modules/${MODID}.new
    cd /data/adb/modules/${MODID}.new
    unzip -oq /data/local/tmp/${MODID}-${VER}.zip
    chmod 755 service.sh action.sh uninstall.sh bin/call_record.sh bin/call_recordd.sh bin/clean.sh build.sh
    chmod 644 module.prop config.conf README.md LICENSE webroot/index.html
    mkdir -p /data/adb/${MODID}/run
    if [ ! -f /data/adb/${MODID}/config.conf ]; then
      cp /data/adb/modules/${MODID}.new/config.conf /data/adb/${MODID}/config.conf
    fi
    chmod 600 /data/adb/${MODID}/config.conf
    rm -rf /data/adb/modules/${MODID}
    mv /data/adb/modules/${MODID}.new /data/adb/modules/${MODID}
    rm -f /data/adb/modules/${MODID}/disable
    /system/bin/sh /data/adb/modules/${MODID}/bin/call_record.sh restart
  '"
fi
