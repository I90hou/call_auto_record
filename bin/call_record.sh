#!/system/bin/sh
MODDIR=/data/adb/modules/call_auto_record
DATA=/data/adb/call_auto_record
BB=/data/adb/ksu/bin/busybox
CONF="$DATA/config.conf"
LOG="$DATA/daemon.log"
STATE="$DATA/state"
STARRED="$DATA/starred.list"
REC_ROOT=/data/media/0/Record
RUNDIR="$DATA/run"
PIDFILE="$RUNDIR/call_recordd.pid"
RECPID="$RUNDIR/recorder.pid"

[ -x "$BB" ] || BB=busybox
mkdir -p "$DATA" "$RUNDIR"
if [ ! -f "$CONF" ] && [ -f "$MODDIR/config.conf" ]; then
    cp -f "$MODDIR/config.conf" "$CONF" 2>/dev/null
fi

jesc() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr '\n\r' '  '
}

file_get() {
    f="$1"; k="$2"; def="$3"
    v=$(awk -F= -v k="$k" '$1==k {sub(/^[^=]*=/,""); print; exit}' "$f" 2>/dev/null)
    [ -n "$v" ] || v="$def"
    printf '%s' "$v"
}

cfg_get() {
    key="$1"; def="$2"
    v=$(awk -F= -v k="$key" '$1==k {sub(/^[^=]*=/,""); print; exit}' "$CONF" 2>/dev/null | sed 's/^[ \t\r]*//; s/[ \t\r]*$//')
    [ -n "$v" ] || v="$def"
    printf '%s' "$v"
}

clean_val() {
    printf '%s' "$1" | sed 's/^[ \t\r]*//; s/[ \t\r]*$//; s/^"//; s/"$//; s/^'"'"'//; s/'"'"'$//'
}

is_running() {
    [ -f "$PIDFILE" ] || return 1
    pid=$(cat "$PIDFILE" 2>/dev/null)
    [ -n "$pid" ] || return 1
    [ -r "/proc/$pid/cmdline" ] || return 1
    grep -q "call_recordd" "/proc/$pid/cmdline" 2>/dev/null
}

start() {
    if is_running; then
        echo "already running pid=$(cat "$PIDFILE")"
        return 0
    fi
    rm -f "$PIDFILE"
    mkdir -p "$RUNDIR" "$REC_ROOT"
    if [ ! -f "$CONF" ] && [ -f "$MODDIR/config.conf" ]; then
        cp -f "$MODDIR/config.conf" "$CONF" 2>/dev/null
    fi
    # 通过 busybox setsid 启动守护，完全脱离 WebUI/App 会话
    "$BB" setsid sh "$MODDIR/bin/call_recordd.sh" >/dev/null 2>&1 < /dev/null &
    i=0
    while [ "$i" -lt 30 ]; do
        sleep 0.2
        if is_running; then
            echo "started pid=$(cat "$PIDFILE")"
            return 0
        fi
        i=$((i + 1))
    done
    echo "start failed" >&2
    return 1
}

stop() {
    if [ -f "$PIDFILE" ]; then
        pid=$(cat "$PIDFILE" 2>/dev/null)
        if [ -n "$pid" ] && [ -d "/proc/$pid" ]; then
            kill "$pid" 2>/dev/null
            i=0
            while [ "$i" -lt 25 ]; do
                [ -d "/proc/$pid" ] || break
                sleep 0.2
                i=$((i + 1))
            done
            if [ -d "/proc/$pid" ]; then
                kill -9 "$pid" 2>/dev/null
            fi
        fi
    fi
    if [ -f "$RECPID" ]; then
        rpid=$(cat "$RECPID" 2>/dev/null)
        if [ -n "$rpid" ] && [ -d "/proc/$rpid" ]; then
            kill "$rpid" 2>/dev/null
            sleep 0.3
            [ -d "/proc/$rpid" ] && kill -9 "$rpid" 2>/dev/null
        fi
    fi
    # 清理可能残留的录音监控进程
    "$BB" pkill -f "call_auto_record/bin/recorder.dex" 2>/dev/null
    # 清理音量键监听进程（getevent）
    gepid=""
    [ -f "$RUNDIR/getevent.pid" ] && gepid=$(cat "$RUNDIR/getevent.pid" 2>/dev/null)
    if [ -n "$gepid" ] && [ -r "/proc/$gepid/cmdline" ] && grep -q "getevent" "/proc/$gepid/cmdline" 2>/dev/null; then
        kill "$gepid" 2>/dev/null
    fi
    rm -f "$RUNDIR/getevent.pid"
    rm -f "$PIDFILE" "$RECPID"
    echo "stopped"
    return 0
}

restart() {
    stop >/dev/null 2>&1
    start
}

status_text() {
    is_running && dr="运行中 (pid=$(cat "$PIDFILE"))" || dr="未运行"
    echo "模块: ${MODDIR}"
    echo "守护进程: $dr"
    echo "状态: $(file_get "$STATE" state idle)"
    echo "当前号码: $(file_get "$STATE" number -)"
    echo "当前文件: $(file_get "$STATE" file -)"
    echo "错误: $(file_get "$STATE" error -)"
    echo "配置: ENABLED=$(cfg_get ENABLED 1) RECORD_UNKNOWN=$(cfg_get RECORD_UNKNOWN 1) TRIGGER_MODE=$(cfg_get TRIGGER_MODE combo) SELECTED_NUMBERS=$(cfg_get SELECTED_NUMBERS '') KEEP_DAYS=$(cfg_get KEEP_DAYS 30) CLEAN_INTERVAL_HOURS=$(cfg_get CLEAN_INTERVAL_HOURS 24)"
}

status_json() {
    mod_disabled=0
    [ -f "$MODDIR/disable" ] && mod_disabled=1

    daemon_running=0
    pid=""
    if is_running; then
        daemon_running=1
        pid=$(cat "$PIDFILE" 2>/dev/null)
    fi

    rec_running=0
    if [ -f "$RECPID" ]; then
        rpid=$(cat "$RECPID" 2>/dev/null)
        [ -n "$rpid" ] && [ -d "/proc/$rpid" ] && rec_running=1
    fi

    st_state=$(file_get "$STATE" state idle)
    st_number=$(file_get "$STATE" number "")
    st_file=$(file_get "$STATE" file "")
    st_error=$(file_get "$STATE" error "")
    st_updated=$(file_get "$STATE" updated 0)
    case "$st_updated" in ''|*[!0-9]*) st_updated=0 ;; esac

    disk_kb=$("$BB" du -sk "$REC_ROOT" 2>/dev/null | awk '{print $1}')
    case "$disk_kb" in ''|*[!0-9]*) disk_kb=0 ;; esac

    starred_count=0
    [ -f "$STARRED" ] && starred_count=$(wc -l < "$STARRED" 2>/dev/null | tr -d ' ')
    case "$starred_count" in ''|*[!0-9]*) starred_count=0 ;; esac

    last_clean=$(cat "$DATA/.last_clean" 2>/dev/null)
    case "$last_clean" in ''|*[!0-9]*) last_clean=0 ;; esac
    interval_h=$(cfg_get CLEAN_INTERVAL_HOURS 24)
    case "$interval_h" in ''|*[!0-9]*) interval_h=24 ;; esac
    next_clean=$((last_clean + interval_h * 3600))

    printf '{"module_disabled":%s,"daemon_running":%s,"recorder_running":%s,"pid":"%s","state":"%s","number":"%s","file":"%s","error":"%s","updated":%s,"disk_kb":%s,"starred_count":%s,"last_clean":%s,"next_clean":%s,"config":{"ENABLED":"%s","RECORD_UNKNOWN":"%s","TRIGGER_MODE":"%s","SELECTED_NUMBERS":"%s","KEEP_DAYS":"%s","CLEAN_INTERVAL_HOURS":"%s"}}\n' \
        "$mod_disabled" "$daemon_running" "$rec_running" "$pid" \
        "$(jesc "$st_state")" "$(jesc "$st_number")" "$(jesc "$st_file")" "$(jesc "$st_error")" "$st_updated" \
        "$disk_kb" "$starred_count" "$last_clean" "$next_clean" \
        "$(jesc "$(cfg_get ENABLED 1)")" "$(jesc "$(cfg_get RECORD_UNKNOWN 1)")" "$(jesc "$(cfg_get TRIGGER_MODE combo)")" \
        "$(jesc "$(cfg_get SELECTED_NUMBERS '')")" "$(jesc "$(cfg_get KEEP_DAYS 30)")" "$(jesc "$(cfg_get CLEAN_INTERVAL_HOURS 24)")"
}

set_config() {
    [ $# -gt 0 ] || { echo "no config arguments" >&2; return 1; }
    cp -f "$CONF" "$CONF.bak" 2>/dev/null
    cp -f "$CONF" "$CONF.new" 2>/dev/null
    [ -f "$CONF.new" ] || : > "$CONF.new"

    for kv in "$@"; do
        k=${kv%%=*}
        v=${kv#*=}
        case "$k" in
            ENABLED|RECORD_UNKNOWN)
                case "$v" in
                    0|1) ;;
                    *) echo "invalid $k: $v" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1 ;;
                esac
                ;;
            TRIGGER_MODE)
                case "$v" in
                    off|combo) ;;
                    *) echo "invalid TRIGGER_MODE: $v" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1 ;;
                esac
                ;;
            SELECTED_NUMBERS)
                v=$(printf '%s' "$v" | sed 's/[ \t\r]//g; s/[，；]/;/g')
                case "$v" in
                    '') ;;
                    *[!0-9+,\;]*) echo "invalid SELECTED_NUMBERS" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1 ;;
                esac
                v=$(printf '%s' "$v" | tr ';' ',' | sed 's/,,*/,/g; s/^,//; s/,$//')
                ;;
            KEEP_DAYS)
                case "$v" in
                    ''|*[!0-9]*) echo "invalid KEEP_DAYS: $v" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1 ;;
                esac
                if [ "$v" -gt 3650 ]; then echo "invalid KEEP_DAYS: $v" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1; fi
                ;;
            CLEAN_INTERVAL_HOURS)
                case "$v" in
                    ''|*[!0-9]*) echo "invalid CLEAN_INTERVAL_HOURS: $v" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1 ;;
                esac
                if [ "$v" -lt 1 ] || [ ${#v} -gt 8 ]; then echo "invalid CLEAN_INTERVAL_HOURS: $v" >&2; cp -f "$CONF.bak" "$CONF" 2>/dev/null; rm -f "$CONF.new"; return 1; fi
                ;;
            *)
                echo "unknown key: $k" >&2
                cp -f "$CONF.bak" "$CONF" 2>/dev/null
                rm -f "$CONF.new"
                return 1
                ;;
        esac
        awk -v k="$k" -v v="$v" 'BEGIN{done=0} index($0, k"=")==1 {print k"="v; done=1; next} {print} END{if(!done) print k"="v}' "$CONF.new" > "$CONF.new2" && mv -f "$CONF.new2" "$CONF.new"
    done
    mv -f "$CONF.new" "$CONF"
    chmod 644 "$CONF" 2>/dev/null
    echo OK
    return 0
}

list_numbers() {
    printf '['
    first=1
    for d in "$REC_ROOT"/*; do
        [ -d "$d" ] || continue
        folder=$(basename "$d")
        count=$(find "$d" -maxdepth 1 -type f \( -name '*.m4a' -o -name '*.amr' -o -name '*.3gp' \) 2>/dev/null | wc -l | tr -d ' ')
        [ "$count" -gt 0 ] || continue
        size_kb=$("$BB" du -sk "$d" 2>/dev/null | awk '{print $1}')
        case "$size_kb" in ''|*[!0-9]*) size_kb=0 ;; esac
        [ "$first" -eq 1 ] || printf ','
        first=0
        printf '{"folder":"%s","count":%s,"size_kb":%s}' "$(jesc "$folder")" "$count" "$size_kb"
    done
    printf ']\n'
}

list_files() {
    folder="$1"
    case "$folder" in
        ''|*/*|*..*|*\'*|*\"*|*\`*|*\$*|*\\*|*" "*)
            echo "invalid folder" >&2
            return 1
            ;;
    esac
    dir="$REC_ROOT/$folder"
    if [ ! -d "$dir" ]; then
        printf '[]\n'
        return 0
    fi
    printf '['
    first=1
    for f in $(ls -t "$dir" 2>/dev/null); do
        p="$dir/$f"
        [ -f "$p" ] || continue
        case "$f" in *.m4a|*.amr|*.3gp) ;; *) continue ;; esac
        rel="$folder/$f"
        size=$("$BB" stat -c %s "$p" 2>/dev/null)
        case "$size" in ''|*[!0-9]*) size=0 ;; esac
        mtime=$("$BB" stat -c %Y "$p" 2>/dev/null)
        case "$mtime" in ''|*[!0-9]*) mtime=0 ;; esac
        starred=0
        if [ -f "$STARRED" ] && grep -Fxq "$rel" "$STARRED" 2>/dev/null; then
            starred=1
        fi
        [ "$first" -eq 1 ] || printf ','
        first=0
        printf '{"name":"%s","rel":"%s","size":%s,"mtime":%s,"starred":%s}' \
            "$(jesc "$f")" "$(jesc "$rel")" "$size" "$mtime" "$starred"
    done
    printf ']\n'
}

read_chunk() {
    rel="$1"
    idx="$2"
    case "$rel" in
        ''|*..*|/*|*\'*|*\"*|*\`*|*\$*|*\\*|*" "*)
            echo "invalid path" >&2
            return 1
            ;;
    esac
    case "$idx" in
        ''|*[!0-9]*)
            echo "invalid index" >&2
            return 1
            ;;
    esac
    f="$REC_ROOT/$rel"
    if [ ! -f "$f" ]; then
        echo "file not found" >&2
        return 1
    fi
    "$BB" dd if="$f" bs=65536 skip="$idx" count=1 2>/dev/null | "$BB" base64
    return 0
}

star_file() {
    rel="$1"
    case "$rel" in
        ''|*..*|/*|*\'*|*\"*|*\`*|*\$*|*\\*|*" "*)
            echo "invalid path" >&2
            return 1
            ;;
    esac
    [ -f "$REC_ROOT/$rel" ] || { echo "file not found" >&2; return 1; }
    touch "$STARRED"
    if ! grep -Fxq "$rel" "$STARRED" 2>/dev/null; then
        printf '%s\n' "$rel" >> "$STARRED"
    fi
    echo OK
}

unstar_file() {
    rel="$1"
    case "$rel" in
        ''|*..*|/*|*\'*|*\"*|*\`*|*\$*|*\\*|*" "*)
            echo "invalid path" >&2
            return 1
            ;;
    esac
    if [ -f "$STARRED" ]; then
        grep -Fxv "$rel" "$STARRED" > "$STARRED.tmp" 2>/dev/null
        mv -f "$STARRED.tmp" "$STARRED"
    fi
    echo OK
}

clean_now() {
    sh "$MODDIR/bin/clean.sh"
    last=$(tail -n 1 "$LOG" 2>/dev/null)
    echo "${last:-已执行清理}"
    return 0
}

enable_mod() {
    rm -f "$MODDIR/disable"
    start
}

disable_mod() {
    touch "$MODDIR/disable"
    stop
}

uninstall_mod() {
    stop >/dev/null 2>&1
    rm -rf "$DATA"
    if [ "$MODDIR" = "/data/adb/modules/call_auto_record" ]; then
        cd / && rm -rf "$MODDIR"
    fi
    echo OK
}

cmd="$1"
[ $# -gt 0 ] && shift

case "$cmd" in
    start) start ;;
    stop) stop ;;
    restart) restart ;;
    status) status_text ;;
    status-json) status_json ;;
    set-config) set_config "$@" ;;
    list-numbers) list_numbers ;;
    list-files) list_files "$1" ;;
    read-chunk) read_chunk "$1" "$2" ;;
    star) star_file "$1" ;;
    unstar) unstar_file "$1" ;;
    clean-now) clean_now ;;
    log) n="${1:-100}"; case "$n" in ''|*[!0-9]*) n=100 ;; esac; tail -n "$n" "$LOG" 2>/dev/null ;;
    enable) enable_mod ;;
    disable) disable_mod ;;
    uninstall) uninstall_mod ;;
    version) echo "1.0.0" ;;
    *)
        echo "usage: call_record.sh {start|stop|restart|status|status-json|set-config K=V...|list-numbers|list-files FOLDER|read-chunk REL INDEX|star REL|unstar REL|clean-now|log [n]|enable|disable|uninstall|version}" >&2
        exit 2
        ;;
esac
