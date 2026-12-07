package com.amber.speaker.sensor;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 在场判定：一道算术题，不是一个状态机。
 *
 * <p>核心只有一行：<b>距最后一次「证据」不到 5 分钟，就是在场</b>。
 * 证据 = PIR 运动、触摸/按键、喊她名字、跟她完成一轮对话、相机看到人。
 *
 * <h3>为什么重写（2026-12-08）</h3>
 * 旧版用 {@code present} 布尔 + 五条 {@code setPresent()} 路径，彼此不知道对方：
 * <ul>
 *   <li>{@code present=false} 时看门狗直接 return，定时器不再排下一次 → 卡死</li>
 *   <li>{@code true} 时靠周期确认、{@code false} 时靠 60 秒兜底探测 → 两套机制管一件事</li>
 *   <li>外加 quietMisses / quietUnknown / paused / checking，七个变量描述同一个状态</li>
 * </ul>
 * 结果是「有人却判不在」「没人却判在」「动一下就打招呼」轮流出现，而且日志看不出卡在哪。
 *
 * <h3>现在的角色分工</h3>
 * <ul>
 *   <li><b>证据</b>负责延长在场（{@link #noteEvidence}）</li>
 *   <li><b>相机</b>只是续命手段：窗口快到期时看一眼，看到人就续，看不到什么都不做</li>
 *   <li>没有「判离开」这个动作——窗口过期自然就是不在场</li>
 * </ul>
 * 所以「相机认不认得出人」不再是生死问题：认不出只是不续命，不会把你赶走。
 */
public final class PresenceWatch {

    private static final String TAG = "PresenceWatch";

    /** 证据窗口：最后一条证据之后这么久内，都算在场。 */
    private static final long WINDOW_MS = 300000;

    /** 心跳间隔。纯软件，不开相机。 */
    private static final long TICK_MS = 5000;

    /** 窗口剩这么多时，试一次相机续命。 */
    private static final long RENEW_AT_MS = 40000;

    /** 续命尝试的最小间隔（避免相机一直被占着反复开）。 */
    private static final long RENEW_RETRY_MS = 45000;

    /** 不在场时，这么久探一次「有没有人回来」。 */
    private static final long PROBE_INTERVAL_MS = 60000;

    /** 当前实例。给 {@code SayServer} 在 /listen 结束时补一条「听到人声」的证据用。 */
    public static volatile PresenceWatch current;

    public interface Listener {
        void onPresence(boolean near);
    }

    public interface FaceListener {
        void onFaceWidth(float width);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final FaceListener faceListener;
    private final FaceConfirm faceConfirm;

    /** 最后一次证据的时刻（elapsedRealtime）。-1 表示还没有任何证据。 */
    private volatile long lastEvidenceAt = -1;
    /** 只在主线程读写。 */
    private boolean present;
    private boolean paused;
    private boolean cameraBusy;
    private long lastRenewAt;
    private long lastProbeAt;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            evaluate();
            final long now = android.os.SystemClock.elapsedRealtime();
            if (!paused && !cameraBusy) {
                if (present && lastEvidenceAt > 0
                        && now - lastEvidenceAt >= WINDOW_MS - RENEW_AT_MS
                        && now - lastRenewAt >= RENEW_RETRY_MS) {
                    lastRenewAt = now;
                    look("续命");
                } else if (!present && now - lastProbeAt >= PROBE_INTERVAL_MS) {
                    lastProbeAt = now;
                    look("兜底探测");
                }
            }
            main.postDelayed(this, TICK_MS);
        }
    };

    public PresenceWatch(Listener listener, FaceConfirm faceConfirm) {
        this(listener, null, faceConfirm);
    }

    public PresenceWatch(Listener listener, FaceListener faceListener, FaceConfirm faceConfirm) {
        current = this;
        this.listener = listener;
        this.faceListener = faceListener;
        this.faceConfirm = faceConfirm;
        main.postDelayed(tick, TICK_MS);
    }

    /** 在场中？ */
    public boolean present() {
        return present;
    }

    /** 距最后一条证据多少毫秒；从没有过证据时返回 -1。 */
    public long evidenceAgeMs() {
        long t = lastEvidenceAt;
        return t <= 0 ? -1 : android.os.SystemClock.elapsedRealtime() - t;
    }

    /**
     * 记一条证据。任何「人在」的证据都走这里，不需要区分来源的优先级。
     */
    public synchronized void noteEvidence(final String why) {
        lastEvidenceAt = android.os.SystemClock.elapsedRealtime();
        EventLog.log("证据", why);
    }

    /** PIR 运动：人在活动，算在场（同时也刷新「安静了多久」，供靠近唤醒判断）。 */
    public synchronized void onMotion() {
        noteEvidence("PIR");
        evaluate();
    }

    /**
     * PIR 运动，并告诉调用方「这次算不算人重新出现」。
     *
     * <p>判据是<b>当前是否不在场</b>——也就是窗口过期。所以人一直在旁边（哪怕安静坐着，
     * 只要 5 分钟内有任何证据）不会被当成「刚回来」；真的走开一段时间再回来才会。
     */
    public synchronized boolean onMotionArrival() {
        final boolean arrival = !present;
        final long age = evidenceAgeMs();
        Log.i(TAG, "PIR 运动：" + (arrival
                ? "不在场（" + (age < 0 ? "从未有过证据" : "已静默 " + age / 1000 + " 秒") + "）→ 算重新出现"
                : "在场（" + (age < 0 ? "?" : age / 1000 + " 秒前有证据") + "）→ 只是活动了一下"));
        noteEvidence("PIR");
        evaluate();
        return arrival;
    }

    /**
     * 「她正在跟人说话」这类间接证据：只在已判在场时续命，不制造上升沿。
     *
     * <p>为什么：定时播报触发的 /say 屋里可能没人，若在这里凭空造出「人刚走近」，
     * 她反手又来一句「你来啦」。
     */
    public synchronized void refresh() {
        if (present) {
            noteEvidence("对话");
        }
    }

    /**
     * 兼容旧调用：走近唤醒确认结束后调用。
     *
     * <p>语义已变——唤醒本身就是一条证据，不需要再「启动周期确认」。
     */
    public synchronized void startConfirming() {
        noteEvidence("唤醒");
        evaluate();
    }

    /**
     * 兼容旧调用：心跳里低频兜底探测。
     *
     * <p>现在只在「不在场」时用它探一次「是不是有人回来了」；在场时由续命机制负责。
     */
    public synchronized void probe() {
        if (present || paused || cameraBusy) {
            return;
        }
        lastProbeAt = android.os.SystemClock.elapsedRealtime();
        look("兜底探测");
    }

    /** 交互期间暂停相机（相机让给视线追踪），证据机制照常工作。 */
    public synchronized void pause() {
        paused = true;
    }

    public synchronized void resume() {
        paused = false;
    }

    /** 熄屏/睡眠：整体停掉，清空证据。之后有运动会重新开始。 */
    public synchronized void stop() {
        // 注意：这里**不**停心跳。心跳是纯软件的 5 秒一次 evaluate，几乎不耗电；
        // 一旦停掉，熄屏结束时就没人再把它拉起来（旧版正是这样卡死的）。
        cameraBusy = false;
        lastEvidenceAt = -1;
        lastRenewAt = 0;
        lastProbeAt = 0;
        if (present) {
            present = false;
            if (listener != null) {
                listener.onPresence(false);
            }
        }
        Log.i(TAG, "停止（熄屏/睡眠）");
    }

    /** 刷新状态：只有真正变化才通知下游，避免刷屏。 */
    private void evaluate() {
        long t = lastEvidenceAt;
        boolean nowPresent = t > 0 && android.os.SystemClock.elapsedRealtime() - t < WINDOW_MS;
        if (nowPresent == present) {
            return;
        }
        present = nowPresent;
        Log.i(TAG, nowPresent ? "在场（证据窗口内）" : "不在场（证据窗口过期）");
        EventLog.log("在场", nowPresent ? "有证据" : "窗口过期");
        if (listener != null) {
            listener.onPresence(nowPresent);
        }
    }

    /**
     * 开一次相机看有没有人。看到人 = 一条新证据；看不到 / 打不开 = 什么都不做。
     *
     * <p>「打不开」与「没人」必须分开：相机被视线追踪占着时打不开，这时把人判成走了
     * 是 2026-12-06 那个 bug 的根源。
     */
    private void look(final String why) {
        if (faceConfirm == null || cameraBusy) {
            return;
        }
        cameraBusy = true;
        Log.i(TAG, "开相机看一眼（" + why + "）");
        faceConfirm.confirmSized(new FaceConfirm.SizedListener() {
            @Override
            public void onConfirmed(final boolean human, final float width) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cameraBusy = false;
                        if (human) {
                            noteEvidence("相机确认");
                            if (faceListener != null) {
                                faceListener.onFaceWidth(width);
                            }
                        } else if (width == FaceConfirm.UNKNOWN_WIDTH) {
                            Log.i(TAG, "确认没结论（相机不可用），保持原状");
                        } else {
                            Log.i(TAG, "确认没看到人（窗口照常过期）");
                            EventLog.log("确认", "没看到人");
                        }
                        evaluate();
                    }
                });
            }
        });
    }
}
