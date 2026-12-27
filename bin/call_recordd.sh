#!/system/bin/sh
# 守护进程：脱离 App Freezer cgroup，维持录音监控进程(recorder.dex)、刷新通讯录缓存、定时清理
MODDIR=/data/adb/modules/call_auto_record
DATA=/data/adb/call_auto_record
BB=/data/adb/ksu/bin/busybox
CONF="$DATA/config.conf"
LOG="$DATA/daemon.log"
RUNDIR="$DATA/run"
PIDFILE="$RUNDIR/call_recordd.pid"
RECPID="$RUNDIR/recorder.pid"

export PATH=/data/adb/ksu/bin:/system/bin:/system/xbin

# 脱离 App Freezer：切后台/息屏不被冻结，子进程继承
echo $$ > /sys/fs/cgroup/cgroup.procs 2>/dev/null
echo $$ > /dev/cpuctl/top-app/tasks 2>/dev/null

mkdir -p "$DATA" "$RUNDIR"

log_msg() {
    printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*" >> "$LOG"
}

cfg_get() {
    key="$1"; def="$2"
    val=$(awk -F= -v k="$key" '$1==k {sub(/^[^=]*=/,""); print; exit}' "$CONF" 2>/dev/null | sed 's/^[ \t\r]*//; s/[ \t\r]*$//')
    [ -n "$val" ] || val="$def"
    printf '%s' "$val"
}

# 日志超过 512KB 轮转
sz=$(wc -c < "$LOG" 2>/dev/null)
case "$sz" in ''|*[!0-9]*) sz=0 ;; esac
if [ "$sz" -gt 524288 ]; then
    mv -f "$LOG" "$LOG.old" 2>/dev/null
fi

refresh_contacts() {
    tmp="$DATA/contacts.cache.tmp"
    content query --uri content://com.android.contacts/data/phones --projection data1 2>/dev/null \
        | sed -n 's/.*data1=//p' > "$tmp"
    if [ -s "$tmp" ]; then
        mv -f "$tmp" "$DATA/contacts.cache"
        n=$(wc -l < "$DATA/contacts.cache")
        log_msg "通讯录缓存已刷新：$n 条号码"
    else
        rm -f "$tmp"
        log_msg "通讯录缓存刷新失败，沿用旧缓存"
    fi
}

start_recorder() {
    # 清理上次残留
    if [ -f "$RECPID" ]; then
        old=$(cat "$RECPID" 2>/dev/null)
        [ -n "$old" ] && kill "$old" 2>/dev/null
        rm -f "$RECPID"
    fi
    CLASSPATH="$MODDIR/bin/recorder.dex" app_process /system/bin CallRecorder >> "$DATA/recorder.out" 2>&1 &
    rpid=$!
    echo "$rpid" > "$RECPID"
    # 让 app_process 也进入 root cgroup（通常已继承，双保险）
    echo "$rpid" > /sys/fs/cgroup/cgroup.procs 2>/dev/null
    log_msg "录音监控进程已启动 pid=$rpid"
}

cleanup() {
    if [ -f "$RECPID" ]; then
        rpid=$(cat "$RECPID" 2>/dev/null)
        [ -n "$rpid" ] && kill "$rpid" 2>/dev/null
        rm -f "$RECPID"
    fi
    if [ -f "$RUNDIR/getevent.pid" ]; then
        gepid=$(cat "$RUNDIR/getevent.pid" 2>/dev/null)
        if [ -n "$gepid" ] && [ -r "/proc/$gepid/cmdline" ] && grep -q "getevent" "/proc/$gepid/cmdline" 2>/dev/null; then
            kill "$gepid" 2>/dev/null
        fi
        rm -f "$RUNDIR/getevent.pid"
    fi
    rm -f "$PIDFILE"
    log_msg "守护进程停止"
    exit 0
}

# 单实例保护
if [ -f "$PIDFILE" ]; then
    oldpid=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$oldpid" ] && [ -r "/proc/$oldpid/cmdline" ] && grep -q "call_recordd" "/proc/$oldpid/cmdline" 2>/dev/null; then
        echo "already running pid=$oldpid" >&2
        exit 1
    fi
    rm -f "$PIDFILE"
fi

echo $$ > "$PIDFILE"
trap 'cleanup' INT TERM EXIT

log_msg "===== 守护进程启动 pid=$$ ====="
refresh_contacts
start_recorder

last_refresh=$(date +%s)
last_clean=$(cat "$DATA/.last_clean" 2>/dev/null)
case "$last_clean" in ''|*[!0-9]*) last_clean=0 ;; esac
if [ "$last_clean" -eq 0 ]; then
    sh "$MODDIR/bin/clean.sh"
    last_clean=$(date +%s)
fi

while true; do
    sleep 15

    # 确保录音监控进程存活
    alive=0
    if [ -f "$RECPID" ]; then
        rpid=$(cat "$RECPID" 2>/dev/null)
        if [ -n "$rpid" ] && [ -d "/proc/$rpid" ]; then
            alive=1
        fi
    fi
    if [ "$alive" -eq 0 ]; then
        log_msg "检测到录音监控进程退出，重新启动"
        start_recorder
    fi

    now=$(date +%s)

    # 每 6 小时刷新通讯录缓存
    if [ $((now - last_refresh)) -ge 21600 ]; then
        refresh_contacts
        last_refresh=$now
    fi

    # 定时清理
    interval_h=$(cfg_get CLEAN_INTERVAL_HOURS 24)
    case "$interval_h" in ''|*[!0-9]*) interval_h=24 ;; esac
    [ "$interval_h" -ge 1 ] || interval_h=1
    [ ${#interval_h} -le 8 ] || interval_h=24
    last_clean=$(cat "$DATA/.last_clean" 2>/dev/null)
    case "$last_clean" in ''|*[!0-9]*) last_clean=0 ;; esac
    if [ "$last_clean" -eq 0 ] || [ $((now - last_clean)) -ge $((interval_h * 3600)) ]; then
        log_msg "到达清理周期（每 ${interval_h} 小时），开始清理"
        sh "$MODDIR/bin/clean.sh"
    fi
done
