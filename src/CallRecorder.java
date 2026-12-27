import android.content.Context;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * CallRecorder - root daemon: watches call state, records call audio (AAC 32kbps m4a)
 * via AudioRecord(VOICE_CALL) + MediaCodec + MediaMuxer (reflection, no compile-time media stubs).
 *
 * args:
 *   (none)            run daemon
 *   --selftest <sec>  record <sec> seconds via VOICE_CALL to DATA_DIR/selftest.m4a and exit
 */
public class CallRecorder {
    static final String DATA_DIR = "/data/adb/call_auto_record";
    static final String CONFIG_FILE = DATA_DIR + "/config.conf";
    static final String STATE_FILE = DATA_DIR + "/state";
    static final String LOG_FILE = DATA_DIR + "/daemon.log";
    static final String CONTACTS_FILE = DATA_DIR + "/contacts.cache";
    static final String RECORD_ROOT = "/data/media/0/Record";
    static final int SAMPLE_RATE = 16000;
    static final int BITRATE = 32000;

    static boolean enabled = true;
    static boolean recUnknown = true;
    static String triggerMode = "combo"; // off | combo
    static final List<String> selected = new ArrayList<String>();
    static final Set<String> contacts = new HashSet<String>();
    static long contactsMtime = -1;

    static Object tm;
    static Method tmGetCallState;
    static Object vibrator;
    static Method vibrateEffect;
    static Object VIBRATE_WAVE_CREATE;
    static final Object syncLock = new Object();
    static volatile String mode = ""; // "" | auto | manual_call | manual_ambient | auto_pending | manual_call_pending
    static volatile String pendingNumber = "";
    static volatile String pendingFile = "";
    static volatile long pendingCallStart = 0;
    static volatile String pendingKind = ""; // auto | manual_call
    static volatile long callStartMs = 0;
    static volatile boolean stopRec = false;
    static volatile String curFile = "";
    static volatile String curNumber = "";
    static volatile String lastError = "";
    static int trackIndex = -1;

    // ---------- logging / state ----------
    static synchronized void log(String msg) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            String line = "[" + f.format(new Date()) + "] " + msg + "\n";
            FileOutputStream fos = new FileOutputStream(LOG_FILE, true);
            try {
                fos.write(line.getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    static synchronized void writeState(String state, String number, String file, String extra) {
        try {
            String content = "state=" + state + "\n"
                    + "number=" + (number == null ? "" : number) + "\n"
                    + "file=" + (file == null ? "" : file) + "\n"
                    + "error=" + (lastError == null ? "" : lastError) + "\n"
                    + "updated=" + System.currentTimeMillis() + "\n"
                    + (extra == null ? "" : extra);
            File tmp = new File(STATE_FILE + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp, false);
            try {
                fos.write(content.getBytes("UTF-8"));
            } finally {
                fos.close();
            }
            tmp.renameTo(new File(STATE_FILE));
        } catch (Throwable ignored) {
        }
    }

    // ---------- config ----------
    static String readText(File f) {
        StringBuilder sb = new StringBuilder();
        try {
            FileReader fr = new FileReader(f);
            char[] buf = new char[1024];
            int n;
            while ((n = fr.read(buf)) > 0) sb.append(buf, 0, n);
            fr.close();
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    static String trim(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() >= 2) {
            char a = s.charAt(0), b = s.charAt(s.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'')) s = s.substring(1, s.length() - 1);
        }
        return s.trim();
    }

    static String normDigits(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    static void loadConfig() {
        String txt = readText(new File(CONFIG_FILE));
        selected.clear();
        String[] lines = txt.split("\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim();
            String v = trim(line.substring(eq + 1));
            if (k.equals("ENABLED")) enabled = !(v.equals("0") || v.equalsIgnoreCase("false"));
            else if (k.equals("RECORD_UNKNOWN")) recUnknown = !(v.equals("0") || v.equalsIgnoreCase("false"));
            else if (k.equals("TRIGGER_MODE")) {
                String tm = v.toLowerCase();
                // 仅保留 combo（音量上+下同时按住）与 off（关闭），“音量下连按5次”已取消
                if (tm.equals("off")) triggerMode = "off";
                else triggerMode = "combo";
            } else if (k.equals("VOLUME_TRIGGER")) {
                // 旧配置兼容：0=关，其余统一按 combo 处理（旧 vol5 触发已取消）
                if (v.equals("0") || v.equalsIgnoreCase("false")) triggerMode = "off";
                else triggerMode = "combo";
            } else if (k.equals("SELECTED_NUMBERS")) {
                String[] parts = v.split("[,;，；\\s]+");
                for (String p : parts) {
                    String n = normDigits(p);
                    if (!n.isEmpty() && !selected.contains(n)) selected.add(n);
                }
            }
        }
    }

    static void loadContacts() {
        try {
            File f = new File(CONTACTS_FILE);
            if (!f.exists()) return;
            long mt = f.lastModified();
            if (mt == contactsMtime) return;
            contacts.clear();
            BufferedReader br = new BufferedReader(new FileReader(f));
            String line;
            while ((line = br.readLine()) != null) {
                String n = normDigits(line);
                if (!n.isEmpty()) contacts.add(n);
            }
            br.close();
            contactsMtime = mt;
        } catch (Throwable ignored) {
        }
    }

    static boolean numMatches(String incoming, String stored) {
        if (incoming == null || stored == null) return false;
        String a = normDigits(incoming), b = normDigits(stored);
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        if (a.length() >= 7 && b.length() >= 7) {
            if (a.endsWith(b) || b.endsWith(a)) return true;
        }
        return false;
    }

    static boolean isInContacts(String number) {
        if (number == null || normDigits(number).isEmpty()) return false;
        String n = normDigits(number);
        if (contacts.contains(n)) return true;
        for (String c : contacts) {
            if (numMatches(n, c)) return true;
        }
        return false;
    }

    static boolean isSelected(String number) {
        for (String s : selected) {
            if (numMatches(number, s)) return true;
        }
        return false;
    }

    // ---------- reflection helpers ----------
    static Object staticCall(String cls, String name, Class<?>[] pt, Object... args) throws Exception {
        Class<?> c = Class.forName(cls);
        Method m = c.getMethod(name, pt);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    static Object invoke(Object o, Method m, Object... args) throws Exception {
        return m.invoke(o, args);
    }

    static Method method(Object o, String name, Class<?>... pt) throws Exception {
        Method m = o.getClass().getMethod(name, pt);
        m.setAccessible(true);
        return m;
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ---------- telephony ----------
    static int getCallState() {
        try {
            if (tmGetCallState == null) {
                if (tm == null) return 0;
                tmGetCallState = tm.getClass().getMethod("getCallState");
                tmGetCallState.setAccessible(true);
            }
            Object r = tmGetCallState.invoke(tm);
            return r == null ? 0 : ((Integer) r).intValue();
        } catch (Throwable t) {
            return 0;
        }
    }

    static String runShell(String cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int lines = 0;
            while ((line = br.readLine()) != null && lines < 200) {
                sb.append(line).append('\n');
                lines++;
            }
            br.close();
            p.waitFor();
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    static String fetchNumberFromRegistry() {
        String out = runShell("dumpsys telephony.registry");
        if (out.isEmpty()) return "";
        String[] lines = out.split("\n");
        List<int[]> states = new ArrayList<int[]>();
        List<String> nums = new ArrayList<String>();
        int curState = 0;
        StringBuilder curNum = new StringBuilder();
        boolean inBlock = false;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("Phone Id=")) {
                if (inBlock) {
                    states.add(new int[]{curState});
                    nums.add(curNum.toString());
                }
                inBlock = true;
                curState = 0;
                curNum.setLength(0);
            } else if (t.startsWith("mCallState=")) {
                try {
                    curState = Integer.parseInt(t.substring("mCallState=".length()).trim());
                } catch (Throwable ignored) {
                }
            } else if (t.startsWith("mCallIncomingNumber=")) {
                curNum.setLength(0);
                curNum.append(t.substring("mCallIncomingNumber=".length()).trim());
            } else if (t.startsWith("mPreciseCallState=")) {
                // ignore
            }
        }
        if (inBlock) {
            states.add(new int[]{curState});
            nums.add(curNum.toString());
        }
        String fallback = "";
        for (int i = 0; i < states.size(); i++) {
            int st = states.get(i)[0];
            String num = i < nums.size() ? nums.get(i) : "";
            if (st != 0 && !num.isEmpty()) return num;
            if (st != 0 && fallback.isEmpty()) fallback = num;
        }
        return fallback;
    }

    static String fetchNumberFromCallLog() {
        String out = runShell("content query --uri content://call_log/calls --projection number --sort 'date DESC' 2>/dev/null | head -2");
        String[] lines = out.split("\n");
        for (String l : lines) {
            int idx = l.indexOf("number=");
            if (idx >= 0) {
                String n = l.substring(idx + 7).trim();
                int comma = n.indexOf(',');
                if (comma >= 0) n = n.substring(0, comma).trim();
                if (!n.isEmpty() && !n.equals("null")) return n;
            }
        }
        return "";
    }

    static String fetchNumberFromCallLogSince(long startMs) {
        for (int attempt = 0; attempt < 3; attempt++) {
            String out = runShell("content query --uri content://call_log/calls --projection number:date --sort 'date DESC' 2>/dev/null | head -6");
            String[] lines = out.split("\n");
            String bestNum = "";
            long bestDiff = Long.MAX_VALUE;
            for (String l : lines) {
                int ni = l.indexOf("number=");
                int di = l.indexOf("date=");
                if (ni < 0 || di < 0) continue;
                String num = l.substring(ni + 7);
                int comma = num.indexOf(',');
                if (comma >= 0) num = num.substring(0, comma);
                num = num.trim();
                String ds = l.substring(di + 5).trim();
                int comma2 = ds.indexOf(',');
                if (comma2 >= 0) ds = ds.substring(0, comma2);
                long d;
                try {
                    d = Long.parseLong(ds.trim());
                } catch (Throwable e) {
                    continue;
                }
                long diff = Math.abs(d - startMs);
                if (diff <= 120000 && diff < bestDiff) {
                    bestDiff = diff;
                    bestNum = num;
                }
            }
            if (!bestNum.isEmpty()) return bestNum;
            sleep(500);
        }
        return "";
    }

    static String formatStamp(long ms) {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date(ms));
    }

    static void movePending(File pf, String folder, long startMs) {
        try {
            File dir = new File(RECORD_ROOT, folder);
            if (!dir.exists()) dir.mkdirs();
            String base = folder + "_" + formatStamp(startMs);
            File dest = new File(dir, base + ".m4a");
            int i = 1;
            while (dest.exists()) {
                dest = new File(dir, base + "_" + i + ".m4a");
                i++;
            }
            boolean ok = pf.renameTo(dest);
            if (!ok) {
                FileInputStream in = new FileInputStream(pf);
                FileOutputStream out = new FileOutputStream(dest);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                out.close();
                pf.delete();
            }
            log("录音归档: " + dest.getAbsolutePath() + " (" + (dest.length() / 1024) + " KB)");
        } catch (Throwable t) {
            log("归档失败: " + t + " from=" + pf);
        }
    }

    // 处理去电暂存录音：通话结束后用通话记录匹配号码，再决定归档或删除
    static void resolvePending() {
        String f = pendingFile;
        pendingFile = "";
        if (f == null || f.isEmpty()) return;
        File pf = new File(f);
        long start = pendingCallStart;
        String kind = pendingKind;
        pendingKind = "";
        boolean exists = pf.exists();
        String number = fetchNumberFromCallLogSince(start);
        if (number == null) number = "";
        if (number.isEmpty()) {
            boolean keep = "manual_call".equals(kind) || recUnknown;
            if (keep && exists) {
                log("去电号码识别失败，按未知号码保留");
                movePending(pf, "未知号码", start);
            } else if (exists) {
                pf.delete();
                log("去电号码识别失败，丢弃暂存录音");
            }
            return;
        }
        boolean selectedHit = isSelected(number);
        boolean contact = isInContacts(number);
        boolean unknown = !contact;
        boolean record = enabled && (selectedHit || (recUnknown && unknown));
        if ("manual_call".equals(kind)) record = true;
        log("去电号码识别: " + number + " selected=" + selectedHit + " contact=" + contact
                + " unknown=" + unknown + " -> " + (record ? "保留" : "丢弃"));
        if (record && exists) {
            movePending(pf, safeName(number), start);
        } else if (exists) {
            pf.delete();
        }
    }

    static String safeName(String number) {
        String n = normDigits(number);
        return n.isEmpty() ? "未知号码" : n;
    }

    // ---------- recorder ----------
    static String stamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }

    static class RecorderThread extends Thread {
        final String number;
        final File outFile;
        final long maxMs;
        final int audioSource;

        RecorderThread(String number, File outFile, long maxMs, int audioSource) {
            this.number = number;
            this.outFile = outFile;
            this.maxMs = maxMs;
            this.audioSource = audioSource;
            setName("call-recorder");
        }

        @Override
        public void run() {
            Object audioRecord = null;
            Object codec = null;
            Object muxer = null;
            boolean muxerStarted = false;
            boolean codecStarted = false;
            boolean arStarted = false;
            try {
                Class<?> arCls = Class.forName("android.media.AudioRecord");
                Class<?> mcCls = Class.forName("android.media.MediaCodec");
                Class<?> mmCls = Class.forName("android.media.MediaMuxer");
                Class<?> mfCls = Class.forName("android.media.MediaFormat");
                Class<?> biCls = Class.forName("android.media.MediaCodec$BufferInfo");

                int minBuf = (Integer) staticCall("android.media.AudioRecord", "getMinBufferSize",
                        new Class[]{int.class, int.class, int.class}, SAMPLE_RATE, 16, 2);
                int bufSize = Math.max(minBuf * 2, 8192);
                audioRecord = arCls.getConstructor(int.class, int.class, int.class, int.class, int.class)
                        .newInstance(audioSource, SAMPLE_RATE, 16, 2, bufSize);
                Object arState = method(audioRecord, "getState").invoke(audioRecord);
                if (!(arState instanceof Integer) || ((Integer) arState).intValue() != 1) {
                    throw new Exception("AudioRecord init failed, state=" + arState);
                }
                Method arStart = method(audioRecord, "startRecording");
                Method arStop = method(audioRecord, "stop");
                Method arRelease = method(audioRecord, "release");
                Method arRead = method(audioRecord, "read", byte[].class, int.class, int.class);
                arStart.invoke(audioRecord);
                arStarted = true;

                Object format = mfCls.getMethod("createAudioFormat", String.class, int.class, int.class)
                        .invoke(null, "audio/mp4a-latm", SAMPLE_RATE, 1);
                mfCls.getMethod("setInteger", String.class, int.class).invoke(format, "bitrate", BITRATE);
                mfCls.getMethod("setInteger", String.class, int.class).invoke(format, "aac-profile", 2);
                mfCls.getMethod("setInteger", String.class, int.class).invoke(format, "max-input-size", 16384);

                codec = mcCls.getMethod("createEncoderByType", String.class).invoke(null, "audio/mp4a-latm");
                Class<?> cryptoCls = Class.forName("android.media.MediaCrypto");
                Class<?> surfCls = Class.forName("android.view.Surface");
                mcCls.getMethod("configure", mfCls, surfCls, cryptoCls, int.class)
                        .invoke(codec, format, null, null, 1);
                Method mcStart = method(codec, "start");
                Method mcStop = method(codec, "stop");
                Method mcRelease = method(codec, "release");
                Method deqIn = method(codec, "dequeueInputBuffer", long.class);
                Method getInBuf = method(codec, "getInputBuffer", int.class);
                Method queueIn = method(codec, "queueInputBuffer", int.class, int.class, int.class, long.class, int.class);
                Method deqOut = method(codec, "dequeueOutputBuffer", biCls, long.class);
                Method getOutBuf = method(codec, "getOutputBuffer", int.class);
                Method relOut = method(codec, "releaseOutputBuffer", int.class, boolean.class);
                Method getOutFmt = method(codec, "getOutputFormat");
                mcStart.invoke(codec);
                codecStarted = true;

                muxer = mmCls.getConstructor(String.class, int.class).newInstance(outFile.getAbsolutePath(), 0);
                Method mmAddTrack = method(muxer, "addTrack", mfCls);
                Method mmStart = method(muxer, "start");
                Method mmWrite = method(muxer, "writeSampleData", int.class, ByteBuffer.class, biCls);
                Method mmStop = method(muxer, "stop");
                Method mmRelease = method(muxer, "release");

                Object bi = biCls.getConstructor().newInstance();
                int offsetField = 0, sizeField = 0, flagsField = 0;
                try {
                    offsetField = biCls.getField("offset").getInt(bi);
                    sizeField = biCls.getField("size").getInt(bi);
                    flagsField = biCls.getField("flags").getInt(bi);
                } catch (Throwable ignored) {
                }

                byte[] pcm = new byte[4096];
                long ptsUs = 0;
                long startMs = System.currentTimeMillis();
                trackIndex = -1;
                boolean eosQueued = false;

                while (!stopRec) {
                    if (maxMs > 0 && System.currentTimeMillis() - startMs >= maxMs) break;

                    int n = (Integer) arRead.invoke(audioRecord, pcm, 0, pcm.length);
                    if (n > 0) {
                        int inIdx = (Integer) deqIn.invoke(codec, 10000L);
                        if (inIdx >= 0) {
                            ByteBuffer ib = (ByteBuffer) getInBuf.invoke(codec, inIdx);
                            ib.clear();
                            ib.put(pcm, 0, n);
                            queueIn.invoke(codec, inIdx, 0, n, ptsUs, 0);
                            ptsUs += (long) (n / 2) * 1000000L / SAMPLE_RATE;
                        }
                    }

                    while (true) {
                        int outIdx = (Integer) deqOut.invoke(codec, bi, 0L);
                        if (outIdx == -2) { // INFO_OUTPUT_FORMAT_CHANGED
                            Object outFmt = getOutFmt.invoke(codec);
                            trackIndex = (Integer) mmAddTrack.invoke(muxer, outFmt);
                            mmStart.invoke(muxer);
                            muxerStarted = true;
                        } else if (outIdx >= 0) {
                            ByteBuffer ob = (ByteBuffer) getOutBuf.invoke(codec, outIdx);
                            int offset = biCls.getField("offset").getInt(bi);
                            int size = biCls.getField("size").getInt(bi);
                            int flags = biCls.getField("flags").getInt(bi);
                            if (size > 0 && muxerStarted && (flags & 2) == 0) {
                                ob.position(offset);
                                ob.limit(offset + size);
                                mmWrite.invoke(muxer, trackIndex, ob, bi);
                            }
                            boolean eos = (flags & 4) != 0;
                            relOut.invoke(codec, outIdx, false);
                            if (eos) break;
                        } else {
                            break;
                        }
                    }
                }

                // flush end of stream
                if (arStarted) {
                    try {
                        arStop.invoke(audioRecord);
                    } catch (Throwable ignored) {
                    }
                }
                int inIdx = (Integer) deqIn.invoke(codec, 10000L);
                if (inIdx >= 0) {
                    queueIn.invoke(codec, inIdx, 0, 0, ptsUs, 4 /* EOS */);
                    eosQueued = true;
                }
                long drainDeadline = System.currentTimeMillis() + 3000;
                while (eosQueued && System.currentTimeMillis() < drainDeadline) {
                    int outIdx = (Integer) deqOut.invoke(codec, bi, 100L);
                    if (outIdx == -2) {
                        Object outFmt = getOutFmt.invoke(codec);
                        trackIndex = (Integer) mmAddTrack.invoke(muxer, outFmt);
                        mmStart.invoke(muxer);
                        muxerStarted = true;
                    } else if (outIdx >= 0) {
                        ByteBuffer ob = (ByteBuffer) getOutBuf.invoke(codec, outIdx);
                        int offset = biCls.getField("offset").getInt(bi);
                        int size = biCls.getField("size").getInt(bi);
                        int flags = biCls.getField("flags").getInt(bi);
                        if (size > 0 && muxerStarted && (flags & 2) == 0) {
                            ob.position(offset);
                            ob.limit(offset + size);
                            mmWrite.invoke(muxer, trackIndex, ob, bi);
                        }
                        boolean eos = (flags & 4) != 0;
                        relOut.invoke(codec, outIdx, false);
                        if (eos) break;
                    } else if (outIdx == -1) {
                        continue;
                    } else {
                        break;
                    }
                }
                if (codecStarted) {
                    try {
                        mcStop.invoke(codec);
                    } catch (Throwable ignored) {
                    }
                }
                if (muxerStarted) {
                    try {
                        mmStop.invoke(muxer);
                    } catch (Throwable ignored) {
                    }
                }
                if (muxer != null) {
                    try {
                        mmRelease.invoke(muxer);
                    } catch (Throwable ignored) {
                    }
                    muxer = null;
                }
                if (codec != null) {
                    try {
                        mcRelease.invoke(codec);
                    } catch (Throwable ignored) {
                    }
                    codec = null;
                }
                if (audioRecord != null) {
                    try {
                        arRelease.invoke(audioRecord);
                    } catch (Throwable ignored) {
                    }
                    audioRecord = null;
                }

                long len = outFile.length();
                if (len < 512) {
                    lastError = "录音文件过小(" + len + ")，可能失败";
                    log("录音结束但文件过小: " + outFile + " size=" + len);
                    outFile.delete();
                } else {
                    lastError = "";
                    log("录音保存: " + outFile + " (" + (len / 1024) + " KB)");
                }
            } catch (Throwable t) {
                lastError = String.valueOf(t);
                log("录音异常: " + t + " file=" + outFile);
                try {
                    if (audioRecord != null) method(audioRecord, "release").invoke(audioRecord);
                } catch (Throwable ignored) {
                }
                try {
                    if (codec != null) method(codec, "release").invoke(codec);
                } catch (Throwable ignored) {
                }
                try {
                    if (muxer != null) method(muxer, "release").invoke(muxer);
                } catch (Throwable ignored) {
                }
                try {
                    if (outFile.exists() && outFile.length() < 512) outFile.delete();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static RecorderThread current = null;

    // ---------- vibration feedback ----------
    static void initVibrator(Context ctx) {
        try {
            Object vm = ctx.getSystemService("vibrator_manager");
            if (vm == null) vm = ctx.getSystemService("vibrator");
            if (vm == null) return;
            Object vib = vm;
            try {
                vib = vm.getClass().getMethod("getDefaultVibrator").invoke(vm);
            } catch (Throwable ignored) {
            }
            vibrator = vib;
            Class<?> veCls = Class.forName("android.os.VibrationEffect");
            VIBRATE_WAVE_CREATE = veCls.getMethod("createWaveform", long[].class, int.class);
            vibrateEffect = vibrator.getClass().getMethod("vibrate", veCls);
        } catch (Throwable t) {
            log("初始化振动失败: " + t);
        }
    }

    static void vibratePattern(long[] timings) {
        if (vibrator == null) return;
        try {
            if (VIBRATE_WAVE_CREATE != null && vibrateEffect != null) {
                Object effect = ((Method) VIBRATE_WAVE_CREATE).invoke(null, timings, -1);
                vibrateEffect.invoke(vibrator, effect);
                return;
            }
            Method m = vibrator.getClass().getMethod("vibrate", long[].class, int.class);
            m.invoke(vibrator, timings, -1);
        } catch (Throwable t) {
            try {
                Method m = vibrator.getClass().getMethod("vibrate", long.class);
                m.invoke(vibrator, timings[1]);
            } catch (Throwable ignored) {
            }
        }
    }

    // 振动反馈：
    //   开始录音 = 一长 + 一短
    //   结束录音 = 连续快速 3 次短振
    //   录音失败 = 两次长振
    static final long VIB_LONG = 350;
    static final long VIB_SHORT = 80;

    static void vibStart() {
        vibratePattern(new long[]{0, VIB_LONG, 150, VIB_SHORT}); // 一长 + 一短
    }

    static void vibStop() {
        vibratePattern(new long[]{0, 70, 70, 70, 70, 70}); // 连续快速 3 次短振
    }

    static void vibFail() {
        vibratePattern(new long[]{0, VIB_LONG, 200, VIB_LONG}); // 两次长振
    }

    // ---------- recording control ----------
    static boolean isRecording() {
        RecorderThread t = current;
        return t != null && t.isAlive();
    }

    static boolean startRecording(String number, String folder, String prefix, int audioSource, String modeName) {
        try {
            File dir = new File(RECORD_ROOT, folder);
            if (!dir.exists()) dir.mkdirs();
            String base = prefix + "_" + stamp();
            File out = new File(dir, base + ".m4a");
            int i = 1;
            while (out.exists()) {
                out = new File(dir, base + "_" + i + ".m4a");
                i++;
            }
            curFile = out.getAbsolutePath();
            curNumber = number;
            lastError = "";
            stopRec = false;
            mode = modeName;
            log("开始录音:" + modeName + " number=" + number + " file=" + curFile);
            RecorderThread t = new RecorderThread(number, out, 0, audioSource);
            current = t;
            t.start();
            writeState(modeName.startsWith("manual") ? "manual" : "recording", number, curFile, "mode=" + modeName + "\n");
            return true;
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            mode = "";
            log("启动录音失败: " + t);
            writeState("idle", "", "", "");
            return false;
        }
    }

    static void stopRecording() {
        stopRecording(true);
    }

    static void stopRecording(boolean keepStateIdle) {
        RecorderThread t = current;
        if (t != null) {
            stopRec = true;
            try {
                t.join(6000);
            } catch (InterruptedException ignored) {
            }
            if (t.isAlive()) {
                log("录音线程未在 6s 内退出");
                t.interrupt();
            }
            current = null;
        }
        mode = "";
        if (keepStateIdle) {
            writeState("idle", "", "", "");
        }
    }

    // ---------- volume up + down combo manual trigger ----------
    // 仅在同时按住音量上+下时触发；原“音量下连按 5 次”已取消
    static boolean startManualChecked(String number, String folder, String prefix, int audioSource, String modeName) {
        boolean ok = startRecording(number, folder, prefix, audioSource, modeName);
        if (ok) {
            // 稍等片刻确认录音线程已正常启动（AudioRecord/MediaCodec 初始化失败会很快退出）
            sleep(150);
            ok = isRecording() && (lastError == null || lastError.isEmpty());
        }
        return ok;
    }

    static void handleManualTrigger() {
        synchronized (syncLock) {
            try {
                if (isRecording()) {
                    String m = mode;
                    log("音量键触发: 停止录音 (mode=" + m + ")");
                    stopRecording(false);
                    curNumber = "";
                    curFile = "";
                    int cs = getCallState();
                    if (cs == 2 && (m.equals("auto_pending") || m.equals("manual_call_pending")
                            || m.equals("auto") || m.equals("manual_call"))) {
                        // 通话中停止：状态改为“通话中未录音”；暂存录音保留，等挂断后按号码归档
                        writeState("call", pendingNumber, "", "");
                    } else if (!m.equals("auto_pending") && !m.equals("manual_call_pending")) {
                        writeState("idle", "", "", "");
                    }
                    if (lastError != null && !lastError.isEmpty()) vibFail();
                    else vibStop();
                    return;
                }
                int cs = getCallState();
                if (cs == 2) {
                    // 通话中强制录音
                    String number = pendingNumber;
                    if (number == null || number.isEmpty()) number = fetchNumberFromRegistry();
                    if (number == null) number = "";
                    if (number.isEmpty()) {
                        log("音量键触发: 强制通话录音（去电号码待识别）");
                        if (startManualChecked("号码识别中", ".pending", "pending", 4, "manual_call_pending")) {
                            pendingFile = curFile;
                            pendingCallStart = (callStartMs > 0 ? callStartMs : System.currentTimeMillis());
                            pendingKind = "manual_call";
                            vibStart();
                        } else {
                            log("手动录音启动失败");
                            vibFail();
                        }
                        return;
                    }
                    log("音量键触发: 强制通话录音 number=" + number);
                    if (startManualChecked(number, safeName(number), safeName(number), 4, "manual_call")) {
                        vibStart();
                    } else {
                        log("手动录音启动失败");
                        vibFail();
                    }
                } else {
                    // 非通话：麦克风录音
                    log("音量键触发: 手动录音（麦克风）");
                    if (startManualChecked("手动录音", "手动录音", "手动录音", 1, "manual_ambient")) {
                        vibStart();
                    } else {
                        log("手动录音启动失败");
                        vibFail();
                    }
                }
            } catch (Throwable t) {
                log("音量键触发处理异常: " + t);
                vibFail();
            }
        }
    }

    static void startVolumeWatcher() {
        final String tmode = triggerMode;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                log("手动录音按键监听已启动: 模式=" + tmode + "（音量上+下同时按住）");
                while (true) {
                    Process p = null;
                    try {
                        p = Runtime.getRuntime().exec(new String[]{
                                "/system/bin/sh", "-c",
                                "echo $$ > " + DATA_DIR + "/run/getevent.pid; exec /system/bin/getevent -lq"
                        });
                        BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                        String line;
                        boolean volDown = false, volUp = false;
                        long downAt = 0, upAt = 0;
                        boolean comboFired = false;
                        while ((line = br.readLine()) != null) {
                            boolean isVolDown = line.indexOf("KEY_VOLUMEDOWN") >= 0;
                            boolean isVolUp = line.indexOf("KEY_VOLUMEUP") >= 0;
                            if (!isVolDown && !isVolUp) continue;
                            String t = line.trim();
                            boolean isDown = t.endsWith("DOWN");
                            boolean isUp = t.endsWith("UP");
                            if (!isDown && !isUp) continue; // 忽略 REPEAT
                            long now = System.currentTimeMillis();
                            if ("combo".equals(tmode)) {
                                if (isVolDown) {
                                    if (isDown) { volDown = true; downAt = now; }
                                    else { volDown = false; }
                                } else {
                                    if (isDown) { volUp = true; upAt = now; }
                                    else { volUp = false; }
                                }
                                if (volDown && volUp) {
                                    if (!comboFired && Math.abs(downAt - upAt) <= 600) {
                                        comboFired = true;
                                        handleManualTrigger();
                                    }
                                } else if (!volDown && !volUp) {
                                    comboFired = false;
                                }
                            }
                        }
                    } catch (Throwable t2) {
                        log("按键监听异常: " + t2);
                    } finally {
                        if (p != null) {
                            try {
                                p.destroy();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    sleep(2000);
                }
            }
        });
        t.setDaemon(true);
        t.setName("volume-watcher");
        t.start();
    }

    static String sanitizeState(String s) {
        return s == null ? "" : s;
    }

    public static void main(String[] args) {
        for (String a : args) {
            if (a == null) continue;
            if (a.startsWith("DATA_DIR=")) {
                // not used, fixed path for security
            }
        }
        log("CallRecorder 启动 uid=" + android.os.Process.myUid());

        // selftest mode
        if (args.length >= 2 && args[0].equals("--selftest")) {
            long ms = 3000;
            try {
                ms = (long) (Double.parseDouble(args[1]) * 1000);
            } catch (Throwable ignored) {
            }
            File out = new File(DATA_DIR, "selftest.m4a");
            out.delete();
            stopRec = false;
            RecorderThread t = new RecorderThread("selftest", out, ms, 4);
            t.start();
            try {
                t.join(ms + 8000);
            } catch (InterruptedException ignored) {
            }
            log("selftest done size=" + out.length() + " exists=" + out.exists());
            System.out.println("selftest file=" + out.getAbsolutePath() + " size=" + out.length());
            System.exit(0);
            return;
        }

        try {
            android.os.Looper.prepare();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
            tm = ctx.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                tmGetCallState = tm.getClass().getMethod("getCallState");
                tmGetCallState.setAccessible(true);
            }
            initVibrator(ctx);
        } catch (Throwable t) {
            log("初始化 telephony 失败: " + t);
        }

        loadConfig();
        loadContacts();
        log("配置: enabled=" + enabled + " unknown=" + recUnknown + " trigger_mode=" + triggerMode
                + " selected=" + selected + " contacts=" + contacts.size());
        if (!"off".equals(triggerMode)) {
            startVolumeWatcher();
        }

        writeState("idle", "", "", "");
        int state = 0;
        pendingNumber = "";
        long lastContactsCheck = 0;

        while (true) {
            try {
                if (System.currentTimeMillis() - lastContactsCheck > 5000) {
                    lastContactsCheck = System.currentTimeMillis();
                    loadContacts();
                }
                int st = getCallState();
                if (st != state) {
                    synchronized (syncLock) {
                        if (st == 1) { // RINGING
                            if ("manual_ambient".equals(mode) && isRecording()) {
                                log("来电响铃，停止手动录音");
                                stopRecording(false);
                                curNumber = "";
                                curFile = "";
                            }
                            pendingNumber = fetchNumberFromRegistry();
                            log("来电响铃: " + pendingNumber);
                            if (!isRecording()) {
                                writeState("ringing", pendingNumber, "", "");
                            }
                        } else if (st == 2) { // OFFHOOK
                            callStartMs = System.currentTimeMillis();
                            if ("manual_ambient".equals(mode) && isRecording()) {
                                stopRecording(false);
                            }
                            if (!("manual_call".equals(mode) && isRecording())
                                    && !("manual_call_pending".equals(mode) && isRecording())) {
                                boolean incoming = (state == 1);
                                if (incoming) {
                                    // 来电：响铃时已有号码，立即按规则判断
                                    String number = pendingNumber;
                                    if (number == null || number.isEmpty()) number = fetchNumberFromRegistry();
                                    if (number == null) number = "";
                                    boolean selectedHit = isSelected(number);
                                    boolean contact = isInContacts(number);
                                    boolean unknown = !contact;
                                    boolean record = enabled && (selectedHit || (recUnknown && unknown));
                                    log("接通(来电): number=" + number + " selected=" + selectedHit
                                            + " contact=" + contact + " unknown=" + unknown + " -> " + (record ? "录音" : "跳过"));
                                    if (record) {
                                        startRecording(number, safeName(number), safeName(number), 4, "auto");
                                    } else if (!isRecording()) {
                                        writeState("idle", "", "", "");
                                    }
                                    pendingNumber = number;
                                } else {
                                    // 去电：此时系统不提供号码，先暂存录音，挂断后用通话记录匹配号码再决定去留
                                    pendingNumber = "";
                                    if (enabled) {
                                        log("接通(去电): 号码待识别，先暂存录音");
                                        startRecording("号码识别中", ".pending", "pending", 4, "auto_pending");
                                        pendingFile = curFile;
                                        pendingCallStart = callStartMs;
                                        pendingKind = "auto";
                                    } else {
                                        log("接通(去电): 自动录音已关闭 -> 跳过");
                                        writeState("idle", "", "", "");
                                    }
                                }
                            }
                        } else { // IDLE
                            if (state == 2) {
                                log("通话结束");
                            }
                            boolean ambient = "manual_ambient".equals(mode) && isRecording();
                            if (!ambient) {
                                if (isRecording()) {
                                    boolean wasManualCall = "manual_call".equals(mode);
                                    stopRecording(false);
                                    if (wasManualCall) {
                                        if (lastError != null && !lastError.isEmpty()) vibFail();
                                        else vibStop();
                                    }
                                }
                                curNumber = "";
                                curFile = "";
                                writeState("idle", "", "", "");
                                pendingNumber = "";
                                resolvePending();
                            }
                        }
                    }
                    state = st;
                }
            } catch (Throwable t) {
                log("主循环异常: " + t);
            }
            sleep(300);
        }
    }
}
