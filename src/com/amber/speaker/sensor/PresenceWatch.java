package com.amber.speaker.sensor;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 在场停留监视器：把「不可靠的 PIR 运动脉冲」合成「稳定的在场信号」。
 *
 * <p>这颗 hum_sensor（PIR 人体红外）只在检测到<b>运动</b>时发一个 DOWN，约 3 秒后自动
 * 回 UP。人静止坐着时它完全静默。所以它无法单独回答「人是不是还在旁边」——而这正是
 * 契约 §4.2「在场停留搭话」需要的：持续在场满 5 分钟才主动搭一次话。
 *
 * <p>本类解决这个问题：PIR 运动之后，用摄像头周期性地做一次硬件人脸检测（每次 ≤2 秒、
 * 不取帧不落盘，守 §16.1），把「运动信号」和「画面里有没有人」两个证据合并成一个
 * <b>稳定的在场布尔</b>，喂给 {@code WakeState#onPresence}。
 *
 * <pre>
 * PIR 运动 ──┐
 *            ├─ 合并 ──> 稳定「在场/离开」 ──> wake.onPresence(bool)
 * 摄像头周期确认 ──┘
 * </pre>
 *
 * <p>判定规则（务实折中，硬件极限内尽量不误判）：
 * <ul>
 *   <li>任一「运动」或「确认到人脸」都刷新「在场时刻」；</li>
 *   <li>距「在场时刻」超过 {@link #ABSENT_AFTER_MS} 都没再刷新，才判「人走了」。</li>
 * </ul>
 *
 * <p>这样三种情况都覆盖：
 * <ul>
 *   <li>人坐着微动 → PIR 持续刷新 → 在场；</li>
 *   <li>人坐着不动但正对摄像头 → 摄像头确认到人脸刷新 → 在场；</li>
 *   <li>人真走了 → 一段时间后 PIR 无运动、摄像头也确认不到 → 判离开。</li>
 * </ul>
 * 唯一覆盖不了的是「人一动不动且背对摄像头」——这是 PIR + 人脸检测的硬件极限，接受它。
 *
 * <p>摄像头只在「PIR 触发过、疑似在场」期间周期性开（间隔 {@link #CHECK_INTERVAL_MS}），
 * 每次确认完立即关，不是常开。熄屏（睡眠状态）时外部调 {@link #stop()} 整体停掉。
 */
public final class PresenceWatch {

    private static final String TAG = "PresenceWatch";

    /** 摄像头确认间隔：每隔这么久开一次摄像头确认「人还在不在」。20 秒，折中省电与及时。 */
    // 2026-12-06 定案：不再按固定间隔开摄像头。
    // 在场由「证据」维持 —— PIR 运动、听到人声、唤醒、触摸、按键，任何一条都刷新在场时刻。
    // 只有这些证据全断了、静默满 SILENCE_BEFORE_CHECK_MS（5 分钟），才开摄像头确认；连确认两次都没人
    // 才判离开。屋里没人时相机完全不动，既不抢视线追踪，也不白费电。
    private static final long SILENCE_BEFORE_CHECK_MS = 300000;   // 静默 5 分钟才确认
    private static final long CONFIRM_RETRY_MS = 30000;           // 两次确认间隔 30 秒
    /**
     * PIR 触发时，若「上一次有人在的证据」已经过去这么久，就算「重新出现」——
     * 人出去一趟再回来才会打招呼；一直待在旁边动来动去不会反复喊。
     */
    private static final long REAPPEAR_AFTER_MS = 180000;         // 安静 3 分钟算重新出现
    private static final int CONFIRM_ATTEMPTS = 2;                // 连确认两次没人 → 离开

    /**
     * 时间看门狗：只按「多久没有证据」判离开，<b>完全不依赖摄像头</b>。
     *
     * <p>为什么要它：判离开原本只发生在摄像头确认的回调里（{@link #reevaluate()}）。
     * 一旦周期确认没跑起来（相机被视线追踪/识物占住、某次确认失败、或者流程没接上），
     * {@code present} 就永远停在 true —— 再也没有「人走近」的上升沿，走近唤醒整条链路死掉。
     * 2026-12-01 真机就是这么失效的：{@code present:true, presence_s:382}，日志里一条
     * 「稳定判定」都没有。
     *
     * <p>现在把它拆出来：状态只由时间戳决定，任何一路证据（PIR/人脸/说话/按键）都能续命，
     * 超时自动翻 false。摄像头从此只是「加分项」，坏了也不影响主判定。
     */
    private static final long TICK_MS = 5000;

    /**
     * 连续这么久都没有「运动 / 人脸」信号，判「人走了」。
     *
     * <p>60 秒太短（三轮确认看不到脸就走人）；180 秒也不够——2026-12-02 真机反馈
     * 「坐着不动也一直触发走近唤醒」：背对、低头、离得远时人脸检测连续失败，
     * 180 秒就翻 false，人一动就被当成「刚回来」。
     *
     * <p>定在 10 分钟：坐着不动的人，10 分钟里总会有一次抬头/翻身被摄像头抓到，
     * 或者动一下被 PIR 抓到；真走了也就是晚 10 分钟才低头，代价可接受。
     *
     * <p><b>代价</b>：离开 10 分钟以内回来，present 还没翻 false，走近唤醒不会触发
     * （她不会喊「你来啦」）。这个功能本来就是「离开一阵子回来」的场景，符合直觉。
     */
    private static final long ABSENT_AFTER_MS = 600000;

    /** 在场状态变化回调。near=true 表示稳定判定「人在场」，false 表示「人离开」。 */
    public interface Listener {
        void onPresence(boolean near);
    }

    /**
     * 人脸框宽度回调（§8.7 touch 换语义用）：每轮摄像头确认到脸时回调，带最大人脸框的
     * 归一化宽度（±1000 归一化，脸越大越近）。检测不到脸时 width = -1。
     */
    public interface FaceListener {
        void onFaceWidth(float width);
    }

    private final Listener listener;
    private final FaceListener faceListener;
    private final FaceConfirm faceConfirm;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** 当前稳定判定的在场状态。 */
    private boolean present = false;
    /** 最后一次「运动 / 人脸」刷新时刻。 */
    private long lastSeenAt = -1;
    /** 摄像头确认是否正在跑（FaceConfirm 幂等，这里自己再挡一道省得空转）。 */
    private boolean checking = false;
    /** 静默期里连续「确认不到人」的次数，达到 CONFIRM_ATTEMPTS 才判离开。 */
    private int quietMisses = 0;
    /** 静默期里「相机打不开/没结论」的次数。这不等于没人，攒到上限就不再追着开相机。 */
    private int quietUnknown = 0;
    private static final int UNKNOWN_GIVEUP = 3;
    /**
     * 交互期间暂停周期确认。
     *
     * <p>摄像头是单实例：唤醒态 GazeTracker 要持续占着它做视线追踪，而这里每 20 秒
     * 一次 {@code confirmSized} 会连续占住相机 2~5 秒，正好把视线挤掉（真机 2026-12-06
     * 实测：10 次重试 3 秒全失败）。所以进交互时先让它停手，结束再恢复。
     */
    private volatile boolean paused = false;

    /**
     * 当前实例。给 {@code SayServer} 在 /listen 结束时补一条「听到声音 = 人在」的证据用。
     * 为什么走静态：API 22 没有 default 方法，改接口会让所有实现类都被迫跟着改；
     * 静态引用只有一处写入（构造时），读不到就跳过，坏了也不会影响主链路。
     */
    public static volatile PresenceWatch current;

    /** 交互开始：停掉周期确认和兜底探测，把相机让给视线追踪。 */
    public synchronized void pause() {
        paused = true;
        main.removeCallbacks(checkTask);
    }

    /** 交互结束：恢复周期确认（只在判定「在场」时才继续）。 */
    public synchronized void resume() {
        paused = false;
        if (present) {
            scheduleCheck();
        }
    }

    /**
     * 记一条「人在场」的证据：PIR 运动、听到声音、唤醒、触摸、按键都算。
     *
     * <p>原来「在场」只由摄像头人脸确认维持，等于把最贵、最不可靠的手段当唯一依据。
     * 有人说话、有人按她，这些证据比"画面里有没有脸"可靠得多，还完全不占相机。
     * 有了它，相机确认就可以很稀疏（现在 120 秒一次）。
     */
    public synchronized void noteEvidence(final String why) {
        lastSeenAt = android.os.SystemClock.elapsedRealtime();
        if (!present) {
            Log.i(TAG, "在场证据（" + why + "）：判为在场");
            main.post(new Runnable() {
                @Override
                public void run() {
                    setPresent(true);
                }
            });
        }
    }

    private final Runnable checkTask = new Runnable() {
        @Override
        public void run() {
            if (paused) {
                return;
            }
            scheduleCheck();
        }
    };

    /** 纯时间看门狗：不碰摄像头，只负责「超时判离开」。 */
    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            long now = android.os.SystemClock.elapsedRealtime();
            if (!present) {
                return;
            }
            // 静默够久 → 开一次相机确认（不看有没有运动，只看还认不认得出人）。
            // 确认成功会刷新 lastSeenAt，失败则累计 quietMisses，两次都没人才判离开。
            if (!paused && !checking && faceConfirm != null && lastSeenAt >= 0
                    && now - lastSeenAt >= SILENCE_BEFORE_CHECK_MS) {
                Log.i(TAG, "证据断了 " + (now - lastSeenAt) / 1000 + " 秒，开相机确认一次（连续第 "
                        + (quietMisses + 1) + " 次）");
                scheduleCheck();
            }
            // 2026-12-07 去掉 10 分钟硬超时：用户担心「万一摄像头一直没确认到就误判人离开」。
            // 现在只有「两次相机确认都没人」才判离开；相机打不开则是「没结论」，保持在场。
            main.postDelayed(tickTask, TICK_MS);
        }
    };

    /**
     * @param listener     稳定在场状态回调（喂给 {@code WakeState#onPresence}）
     * @param faceConfirm  复用同一个 {@code FaceConfirm} 做摄像头人脸确认（单次 ≤2s）
     */
    public PresenceWatch(Listener listener, FaceConfirm faceConfirm) {
        this(listener, null, faceConfirm);
    }

    /**
     * @param listener     稳定在场状态回调（喂给 {@code WakeState#onPresence}）
     * @param faceListener 人脸框宽度回调（§8.7 估距离用），可为 {@code null}
     * @param faceConfirm  复用同一个 {@code FaceConfirm} 做摄像头人脸确认（单次 ≤2s）
     */
    public PresenceWatch(Listener listener, FaceListener faceListener, FaceConfirm faceConfirm) {
        current = this;
        this.listener = listener;
        this.faceListener = faceListener;
        this.faceConfirm = faceConfirm;
    }

    /**
     * PIR 检测到一次运动（有人活动）。刷新「在场」，并（若尚未在场）进入在场状态。
     *
     * <p><b>不在上升沿立刻开摄像头</b>：人重新走近时，走近唤醒（proximity）需要先做一次
     * 摄像头二次确认，和本类的周期确认共用同一个 FaceConfirm（单实例、单摄像头）。如果这里
     * 抢先 scheduleCheck 占用摄像头，走近唤醒的 confirm 会被 FaceConfirm 的幂等保护直接
     * 「忽略」，导致确认真人的回调永远收不到、走近唤醒失效（这就是「靠近没反应」的根因）。
     *
     * <p>所以上升沿只置状态、不碰摄像头，把摄像头让给走近确认；走近确认结束后由调用方调
     * {@link #startConfirming()} 再启动周期确认。已持续在场时（非上升沿）才直接刷新确认。
     */
    public synchronized void onMotion() {
        touch();
        if (!present) {
            setPresent(true);
            // 上升沿：不在这里 scheduleCheck，把摄像头让给走近确认；
            // 走近确认结束后由调用方调 startConfirming() 再启动周期确认。
            return;
        }
        // 已持续在场：这次只是「还在活动」的刷新，周期确认照常跑（若在确认中则不重复）。
    }

    /**
     * PIR 运动，并告诉调用方「这次算不算人重新出现」。
     *
     * <p>判据是 {@code !present}：<b>之前已经被判定离开过</b>，这次运动才算「回来」。
     * 这是唯一准确的判据——「距上次证据多久」那条是错的（2026-12-02 踩过）：
     * 人坐在旁边、摄像头每 20 秒确认一次，时间戳一直在刷新；只要他离开画面 60 秒
     * 又动一下，就被判成「刚回来」，于是每 90 秒喊一次「你来啦」。
     *
     * <p>现在 present 由时间看门狗保证会翻 false（{@link #tickTask}，180 秒无证据），
     * 所以用回这个判据也不会再卡死：
     * <ul>
     *   <li>人一直在旁边 → present 持续 true → 动一下不算回来；</li>
     *   <li>真走了（180 秒没有任何证据）→ present 翻 false → 回来时第一次 PIR 触发；</li>
     *   <li>摄像头坏了 → 照样 180 秒翻 false，不依赖它。</li>
     * </ul>
     *
     * @return true 表示「之前判过离开，这是回来的第一下」
     */
    public synchronized boolean onMotionArrival() {
        long now = android.os.SystemClock.elapsedRealtime();
        // 判据改成「这次运动之前，安静了多久」，不再看 present。
        // 2026-12-07 的坑：昨天把在场改成证据累积后，present 会长期保持 true（人一直在屋里
        // 说话/走动），于是 PIR 每次都被判成"人还在场，只是活动了一下"，靠近唤醒从此不触发。
        // 旧实现能"用"，靠的其实是每 20 秒一次的人脸确认频繁失败把 present 打回 false —— 那是 bug。
        // 2026-12-07 定案（用户）：靠近唤醒只看「当前是不是离开状态」。
        // 在场由 PIR / 对话 / 唤醒词维持 —— 只要有一条证据就延长 5 分钟；证据断了才开相机
        // 确认两次。所以 present 本身已经是可信信号，不需要再叠一层「安静多久」。
        boolean arrival = !present;
        Log.i(TAG, "PIR 运动：" + (arrival
                ? "离开状态 → 算重新出现，可以打招呼"
                : "在场状态（最近一次证据 " + (lastSeenAt < 0 ? "∞" : (now - lastSeenAt) / 1000 + " 秒前")
                        + "）→ 只是活动了一下"));
        onMotion();
        return arrival;
    }

    /**
     * 走近唤醒确认结束后调用：真正启动「在场」周期确认。
     *
     * <p>由 MainActivity 在走近确认的 onConfirmed 回调里调（无论成功失败），因为这时
     * 摄像头已释放，可以安全开始周期确认了。幂等：已在确认中则忽略。
     */
    public synchronized void startConfirming() {
        // 走近唤醒那一次已经用摄像头确认过「有人」了，这里只负责把在场看门狗跑起来。
        // 之后靠证据（PIR/声音/触摸）维持；等证据断了 3 分钟才再开相机。
        if (present) {
            quietMisses = 0;
            main.removeCallbacks(tickTask);
            main.postDelayed(tickTask, TICK_MS);
        }
    }

    /**
     * 主动探测一次「画面里有没有人」（无 PIR 运动时的兜底）。
     *
     * <p>为什么需要：这颗 PIR 只对横向运动敏感，人从侧面走近、或者一直坐着，它可能
     * 一个事件都不发。真机上的表现就是「走到面前了她也没反应」。所以由 MainActivity
     * 的心跳在 **idle + 亮屏** 时低频（60 秒）调一次这里，用相机硬件人脸检测补上
     * 「有人来了」的判定。仍然只检测、不取帧、不落盘，单次 ≤5 秒（§16.1）。
     *
     * <p>只在「当前判定为不在场」时探测；已经在场就交给正常的 20 秒周期确认。
     */
    public synchronized void probe() {
        if (paused || present || checking || faceConfirm == null) {
            return;
        }
        Log.i(TAG, "主动探测：PIR 没动静，开一次摄像头看人在不在");
        checking = true;
        faceConfirm.confirmSized(new FaceConfirm.SizedListener() {
            @Override
            public void onConfirmed(final boolean human, final float width) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        checking = false;
                        if (human) {
                            touch();
                            if (faceListener != null) {
                                faceListener.onFaceWidth(width);
                            }
                            // 直接切到「在场」：会触发 onPresence(true) 上升沿，
                            // MainActivity 据此做走近唤醒。周期确认由它接着启动。
                            setPresent(true);
                        } else if (faceListener != null) {
                            faceListener.onFaceWidth(-1);
                        }
                    }
                });
            }
        });
    }

    /** 刷新「在场时刻」。任何「人还在」的证据都调这个。 */
    private void touch() {
        lastSeenAt = android.os.SystemClock.elapsedRealtime();
    }

    /** 切换稳定在场状态，只在下游状态真正变化时通知（避免重复喂 onPresence 刷屏）。 */
    private void setPresent(boolean near) {
        if (near == present) {
            return;
        }
        present = near;
        Log.i(TAG, near ? "稳定判定：人在场" : "稳定判定：人离开");
        if (listener != null) {
            listener.onPresence(near);
        }
        if (!near) {
            // 人离开：停掉周期确认和看门狗。
            main.removeCallbacks(checkTask);
            main.removeCallbacks(tickTask);
            checking = false;
        } else {
            // 进入在场：看门狗立刻跑起来。它是纯时间的，不依赖摄像头，
            // 保证「即使一次确认都没成功」也能在 ABSENT_AFTER_MS 后翻回 false。
            main.removeCallbacks(tickTask);
            main.postDelayed(tickTask, TICK_MS);
        }
        // 进入在场时<b>不</b>在这里开摄像头（scheduleCheck），那是走近唤醒确认的活；
        // 由调用方在走近确认结束后调 startConfirming() 启动周期确认。
    }

    /**
     * 刷新「人还在」的证据，但<b>不制造上升沿</b>。
     *
     * <p>用于「她正在跟人说话」这种间接证据：有人在对话，当然算在场。但如果是定时播报
     * 触发的 /say（屋里可能没人），调用 {@link #onMotion()} 会凭空造出一个「人刚走近」，
     * 于是她反手又来一句「你来啦」——所以这里只在已经判为在场时续命，不在场就什么都不做。
     */
    public synchronized void refresh() {
        if (present) {
            touch();
        }
    }

    /** 安排一次摄像头确认（若上一次还没结束就跳过，等下一个周期）。 */
    private void scheduleCheck() {
        if (checking) {
            return;
        }
        // 先把可能已经排队的周期任务撤掉：每次 PIR 运动都会调 startConfirming，
        // 不撤的话队列里会越堆越多，摄像头被连续打开，既费电又和视线追踪抢。
        main.removeCallbacks(checkTask);
        checking = true;
        if (faceListener != null) {
            // 带人脸框宽度的确认：把「脸多大」也交出去，供 §8.7 估距离。
            faceConfirm.confirmSized(new FaceConfirm.SizedListener() {
                @Override
                public void onConfirmed(final boolean human, final float width) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            checking = false;
                            if (human) {
                                touch();  // 确认到人脸：人还在
                                quietMisses = 0;
                                quietUnknown = 0;
                            } else if (width == FaceConfirm.UNKNOWN_WIDTH) {
                                // 相机没打开：没结论。既不算「没人」，也不刷新证据。
                                quietUnknown++;
                                Log.i(TAG, "确认没结论（相机不可用），累计 " + quietUnknown);
                            } else {
                                quietMisses++;
                                Log.i(TAG, "确认没人，累计 " + quietMisses + "/" + CONFIRM_ATTEMPTS);
                            }
                            faceListener.onFaceWidth(human ? width : -1);
                            // 无论确认到与否，先判是否该「离开」，再安排下一次确认
                            reevaluate();
                        }
                    });
                }
            });
        } else {
            faceConfirm.confirm(new FaceConfirm.Listener() {
                @Override
                public void onConfirmed(final boolean human) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            checking = false;
                            if (human) {
                                touch();  // 确认到人脸：人还在
                                quietMisses = 0;
                                quietUnknown = 0;
                            } else {
                                // 这条分支不带宽度信息（只看 bool），无法区分「没结论」，按没人算。
                                quietMisses++;
                            }
                            // 无论确认到与否，先判是否该「离开」，再安排下一次确认
                            reevaluate();
                        }
                    });
                }
            });
        }
    }

    /** 确认回调后：判断是否超时该判离开；还在场则安排下一次确认。 */
    private void reevaluate() {
        long now = android.os.SystemClock.elapsedRealtime();
        // 不再按「多久没有证据」判离开：证据断了只是去确认，确认结果说了算。
        if (!present) {
            quietMisses = 0;
            quietUnknown = 0;
            return;
        }
        // 相机连续打不开 → 停手，保持在场。宁可「以为你还在」也不误判离开（用户 2026-12-07 要求）。
        if (quietUnknown >= UNKNOWN_GIVEUP) {
            Log.i(TAG, "相机连续 " + quietUnknown + " 次不可用，停止确认，保持在场");
            return;
        }
        // 连续两次都没确认到人 → 真的走了。
        if (quietMisses >= CONFIRM_ATTEMPTS) {
            Log.i(TAG, "连续 " + quietMisses + " 次确认都没人，判离开");
            setPresent(false);
            return;
        }
        // 还静默着就再确认一次（间隔 30 秒）；期间若来了证据（声音/PIR），
        // lastSeenAt 会被刷新，这里自然就不再排了。
        if (android.os.SystemClock.elapsedRealtime() - lastSeenAt >= SILENCE_BEFORE_CHECK_MS) {
            main.removeCallbacks(checkTask);
            main.postDelayed(checkTask, CONFIRM_RETRY_MS);
        }
    }

    /**
     * 熄屏 / 睡眠时整体停掉：清状态、停周期确认。之后再有运动会重新开始。
     */
    public synchronized void stop() {
        main.removeCallbacks(checkTask);
        main.removeCallbacks(tickTask);
        checking = false;
        if (present) {
            setPresent(false);
        }
        lastSeenAt = -1;
    }
}
