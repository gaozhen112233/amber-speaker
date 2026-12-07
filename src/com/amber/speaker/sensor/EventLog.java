package com.amber.speaker.sensor;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 事件日志：把「在场/证据/确认」这类稀疏但关键的判断落到 /sdcard/amber/events.log。
 *
 * <p>为什么需要它：logcat 是环形缓冲，只留二三十分钟。想回答「今天 PIR 误触发几次」
 * 「她是几点判我不在的」，必须自己写文件。
 *
 * <p>只写判断结果，不写画面、不写声音、不写任何可识别身份的东西——一行一个时间戳和原因。
 * 每天一个文件，超过 {@link #MAX_BYTES} 就不再写（防止塞满存储）。
 */
public final class EventLog {

    private static final String TAG = "AmberEvent";

    private static final String DIR = "/sdcard/amber";
    private static final long MAX_BYTES = 2L * 1024 * 1024;

    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss", Locale.US);
    private static final SimpleDateFormat DAY =
            new SimpleDateFormat("yyyy-MM-dd", Locale.US);

    private static String currentDay = "";
    private static File currentFile;
    private static boolean gaveUp;

    private EventLog() {
    }

    /** 日志坏了不影响主链路，所以对外永远不抛异常。 */
    public static synchronized void log(String tag, String message) {
        if (gaveUp) {
            return;
        }
        try {
            String day = DAY.format(new Date());
            if (!day.equals(currentDay) || currentFile == null) {
                File dir = new File(DIR);
                if (!dir.exists() && !dir.mkdirs()) {
                    gaveUp = true;
                    return;
                }
                currentDay = day;
                currentFile = new File(dir, "events-" + day + ".log");
            }
            if (currentFile.length() > MAX_BYTES) {
                return;
            }
            String line = TIME.format(new Date()) + "  " + tag + "  " + message + "\n";
            FileOutputStream out = new FileOutputStream(currentFile, true);
            try {
                out.write(line.getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Throwable t) {
            // 写不进去就彻底放弃，别每次判断都抛一遍
            gaveUp = true;
            Log.w(TAG, "事件日志不可用：" + t.getMessage());
        }
    }

    /** 最近一天的日志路径，调试用。 */
    public static String path() {
        return new File(DIR, "events-" + DAY.format(new Date()) + ".log").getAbsolutePath();
    }
}
