# call_auto_record 通话自动录音（KernelSU 模块）v1.0.1

一个运行在 KernelSU 上的通话自动录音模块：Android 原生 Java 守护进程（经 `app_process` 运行 DEX）负责监听通话状态并录音，Shell 脚本负责守护和配置，附带单文件 WebUI 配置界面。

## ⚠️ 重要说明（测试范围）

- **本项目仅在作者本人的一台设备上实际测试过**：一加 PJE110（OnePlus），Android 17（SDK 37），KernelSU。
- **其他机型、系统版本、ROM 以及 Magisk / APatch 等其它 root 方案均未经验证**，不保证可用，可能存在无法启动、录不到声音、来电/去电识别不准、音量键触发失效等问题。
- 本项目依赖系统私有行为（`getevent`、`dumpsys telephony.registry`、`content://call_log`、`AudioRecord` 的 `VOICE_CALL` 音源等），不同厂商 ROM 差异较大，请自行测试评估。
- 请遵守所在地区关于通话录音的法律法规，仅用于自己拥有或已获授权的设备与通话。

## 功能

- 自动录制系统电话（来电 / 去电均录）：
  - 未知来电（不在通讯录中的号码）默认录音，可在 WebUI 关闭；
  - 手动号码名单（WebUI 添加，来电去电都录，支持 +86 前缀按后 11 位匹配）。
- 去电号码识别：接通时系统不提供号码，先暂存录音（`.pending`），挂断后按系统通话记录匹配号码，再按规则归档或丢弃。
- 录音格式：AAC-LC 32kbps，16kHz 单声道，`.m4a`。
- 存储路径：`/sdcard/Record/<号码>/<号码>_YYYYMMDD-HHMMSS.m4a`；手动麦克风录音存 `/sdcard/Record/手动录音/`。
- 手动录音触发（可配置）：
  - `combo`（默认）：同时按住音量上 + 音量下，开始 / 停止，两键音量互相抵消（已取消“音量下连按 5 次”触发）；
  - `off`：关闭；
  - 通话中触发 = 强制录当前通话；非通话触发 = 麦克风录音。
  - 振动反馈：**一长 + 一短 = 开始**，**连续快速 3 次短振 = 结束**，**两次长振 = 失败**。
- 录音库（WebUI）：号码下拉 → 录音文件下拉 → 快捷播放 / 星标；星标文件自动清理时跳过。
- 定时清理：按保留天数 + 清理周期（小时，无上限）循环清理，星标保护。
- 日志：`/data/adb/call_auto_record/daemon.log`。
- 限制说明：微信等 VoIP 通话因 Android 音频隐私策略无法获取对方声音，本模块不支持微信通话录音。

## 目录结构

```
call_auto_record/
├── module.prop
├── config.conf              # 默认配置模板
├── service.sh               # 开机自启
├── action.sh                # KernelSU 卡片「执行」查看状态
├── uninstall.sh             # 卸载清理
├── bin/
│   ├── call_record.sh       # 控制脚本（WebUI 后端）
│   ├── call_recordd.sh      # 守护脚本
│   ├── clean.sh             # 清理脚本
│   └── recorder.dex         # 由 src/CallRecorder.java 编译生成
├── src/
│   └── CallRecorder.java    # 录音/通话监控/音量键触发/振动 核心（Java + 反射）
├── webroot/
│   └── index.html           # KernelSU WebUI 单文件页面
└── README.md
```

## 安装

1. 下载 Release 中的 `call_auto_record-v1.0.1.zip`（或用 `zip` 把本目录打包，`module.prop` 位于 zip 根目录）。
2. 在 KernelSU 管理器中「安装模块」选择该 zip，重启手机。
3. 打开模块 WebUI 进行配置；或直接编辑 `/data/adb/call_auto_record/config.conf` 后执行：
   ```sh
   sh /data/adb/modules/call_auto_record/bin/call_record.sh restart
   ```
4. 给应用授予录音/通话相关权限（模块以 root 身份运行，如遇厂商权限限制请自行排查）。

## 运行期数据

- `/data/adb/call_auto_record/`：`config.conf`、`state`、`daemon.log`、`contacts.cache`、`starred.list`、`run/*.pid`
- `/data/media/0/Record/`：录音文件（手机上即 `/sdcard/Record/`）

## 配置项（config.conf）

| 键 | 说明 |
|---|---|
| `ENABLED` | 自动通话录音总开关 1/0 |
| `RECORD_UNKNOWN` | 未知来电是否录音 1/0 |
| `SELECTED_NUMBERS` | 号码名单，逗号分隔，可空 |
| `KEEP_DAYS` | 录音保留天数，0=不清理 |
| `CLEAN_INTERVAL_HOURS` | 清理周期（小时，>=1，无上限） |
| `TRIGGER_MODE` | 手动录音触发：`combo`（音量上+下同时按住）/ `off` |

## 控制脚本

```sh
sh bin/call_record.sh start|stop|restart|status|status-json
sh bin/call_record.sh set-config KEY='VALUE' ...
sh bin/call_record.sh list-numbers | list-files <folder> | star <rel> | unstar <rel> | clean-now | log [n]
```

## 编译 recorder.dex（Java 8 → DEX）

方式一：电脑上使用 JDK + Android SDK（`build-tools` 中的 `d8`）：

```sh
mkdir -p classes out
javac --release 8 -encoding UTF-8 -d classes -cp "$ANDROID_HOME/platforms/android-34/android.jar" src/CallRecorder.java
"$ANDROID_HOME/build-tools/34.0.0/d8" --lib "$ANDROID_HOME/platforms/android-34/android.jar" --min-api 24 --output out $(find classes -name '*.class')
cp out/classes.dex bin/recorder.dex
```

方式二：在手机上的 Zafiro 环境使用自带 ecj/d8 编译：

```sh
CACHE=/data/data/com.niki914.zafiro/code_cache/dex-compiler/<hash>
mkdir -p classes out
dalvikvm -cp "$CACHE/ecj-dex.jar" org.eclipse.jdt.internal.compiler.batch.Main \
  -source 1.8 -target 1.8 -nowarn -proc:none \
  -d classes -cp "$CACHE/stubs.jar" src/CallRecorder.java
dalvikvm -cp "$CACHE/d8-dex.jar" com.android.tools.r8.D8 \
  --lib "$CACHE/stubs.jar" --output out $(find classes -name '*.class')
cp out/classes.dex bin/recorder.dex
```

> 注意：stubs.jar 不含 android.media / android.telephony 类，因此 CallRecorder.java 通过反射调用 AudioRecord、MediaCodec、MediaMuxer、Vibrator 等 API。

## 更新记录

- **v1.0.1**：取消“音量下连按 5 次”触发，仅保留音量上+下同时按住；振动反馈改为 一长+一短=开始、连续 3 次短振=结束、两次长振=失败；启动失败时也会给出失败振动。
- **v1.0.0**：首个版本。

## License

[MIT](LICENSE)