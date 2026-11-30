package com.appscheduler.lsposed;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;

import com.appscheduler.lsposed.model.TaskItem;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 核心执行流程（与 Magisk 版 run_app.sh 等价，全部经 su 执行）：
 * 校验包 → 判断锁屏 → 唤醒 → 广播让 LSPosed 钩子收起 Keyguard
 * → wm dismiss-keyguard → 上滑 + 密码 → 校验 → 逐个启动计划里的 App。
 * <p>
 * 这里只负责「能同步做完的部分」：解锁最多尝试三种自动方式，一旦失败立刻返回，
 * 不会在广播接收器里长时间等待——等待用户手动解锁交给 RunCoordinator 的全局解锁事件监听。
 * 每条 su 命令都有超时，避免 Magisk 授权弹窗无人响应时把线程永久挂住。
 */
public class TaskRunner {

    /** 发给 SystemUI 内 LSPosed 钩子的收起锁屏广播 */
    public static final String ACTION_DISMISS = "com.appscheduler.action.DISMISS_KEYGUARD";
    /** 该广播要求发送方持有同签名权限，防止第三方 App 伪造解锁请求 */
    public static final String DISMISS_PERMISSION = "com.appscheduler.permission.DISMISS_KEYGUARD";
    /** 握手广播：钩子收到后只回一行 logcat，用来验证模块是否真的载入 SystemUI */
    public static final String ACTION_PING = "com.appscheduler.action.PING";
    /** 握手的随机串，钩子把它原样回写，避免读到上一次检测留下的日志 */
    public static final String EXTRA_TOKEN = "token";
    /** 钩子代码的版本号：只在改过 XposedEntry 时递增，握手回包里带上它，用来分辨系统界面里跑的是哪一版钩子 */
    public static final int HOOK_VERSION_CODE = 1;
    public static final String SYSTEMUI_PKG = "com.android.systemui";

    /** 单条 su 命令的超时秒数 */
    private static final int SU_TIMEOUT_SEC = 20;
    /** 等待式启动（am start -W）单独放宽，冷启动慢的应用 20 秒不够 */
    private static final int SU_TIMEOUT_WAIT_SEC = 40;
    /** 强制停止后留给系统回收进程的时间 */
    private static final long FORCE_STOP_SETTLE_MS = 400;

    private static final String CHANNEL_ID = "scheduler";
    /** 通知投递专用线程：任何一次 binder 卡顿都不允许阻塞执行链 */
    private static final java.util.concurrent.ExecutorService NOTIFY_POOL =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    /**
     * 读 su 输出的线程池：一条命令一个读线程太浪费（每次都要新建 1 MB 栈的线程），
     * 统一用一个小池顺序读，命令高峰时也只多一两个线程。
     */
    private static final java.util.concurrent.ExecutorService SU_READER_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "su-reader");
                t.setDaemon(true);
                return t;
            });
    private static volatile boolean channelReady = false;

    private static final int SLIDE_START_PERCENT = 80;
    private static final int SLIDE_END_PERCENT = 25;
    private static final int SLIDE_DURATION_MS = 300;

    public static class Result {
        public int code = -1;
        public String out = "";
        public boolean timeout = false;
    }

    /**
     * 校验包是否已安装。
     *
     * @return 可启动的包列表（未安装的会被写进日志并跳过）
     */
    public static List<String> validate(List<String> packages, StringBuilder log) {
        List<String> runnable = new ArrayList<>();
        if (packages == null) {
            return runnable;
        }
        for (String pkg : packages) {
            if (TextUtils.isEmpty(pkg)) {
                continue;
            }
            Result listed = su("pm list packages " + pkg);
            if (listed.timeout) {
                log.append("等待 root 响应超时，跳过 ").append(pkg).append('\n');
                continue;
            }
            if (!hasPackage(listed.out, pkg)) {
                log.append("设备上已未安装该应用：").append(pkg).append('\n');
                continue;
            }
            runnable.add(pkg);
        }
        return runnable;
    }

    /**
     * 逐个启动应用，解锁已在此之前完成。
     *
     * @param forceColdStart true 先强制停止再启动（冷启动）；false 直接启动，已运行的进程会被切回前台
     * @param launchMode     启动方式，取 TaskItem.LAUNCH_* 常量
     */
    public static boolean launch(List<String> runnable, boolean forceColdStart, String launchMode,
                                StringBuilder log) {
        boolean allOk = true;
        for (String pkg : runnable) {
            if (!isValidPackage(pkg)) {
                log.append("包名不合法，已跳过：").append(pkg).append('\n');
                allOk = false;
                continue;
            }
            if (forceColdStart) {
                Result stop = su("am force-stop --user " + currentUserId() + " " + pkg);
                if (stop.timeout || stop.code != 0) {
                    log.append("强制停止失败（仍尝试启动）：").append(stop.out.trim()).append('\n');
                    allOk = false;
                } else {
                    log.append("先停止 ").append(pkg).append("，再重新启动\n");
                }
                // 给系统一点回收时间，避免 am start 抢在进程真正退出前下发
                sleep(FORCE_STOP_SETTLE_MS);
            } else {
                log.append("未停止 ").append(pkg).append("，直接切换至前台\n");
            }
            boolean ok = launchOne(pkg, launchMode, log);
            if (!ok) {
                allOk = false;
            }
            sleep(600);
        }
        return allOk;
    }

    /** 按计划选择的启动方式拉起单个应用 */
    private static boolean launchOne(String pkg, String launchMode, StringBuilder log) {
        String mode = normalizeMode(launchMode);
        if (TaskItem.LAUNCH_MONKEY.equals(mode)) {
            return launchByMonkey(pkg, log);
        }
        String resolved = resolveLauncherActivity(pkg);
        if (resolved == null) {
            // 不做「自动改用模拟点击」：monkey 会注入触摸/导航事件，在 HyperOS 上会打开
            // 系统「自动旋转屏幕」，副作用比一次启动失败更大，交回用户手动决定。
            log.append("无法解析启动 Activity：").append(pkg)
                    .append("（如确需启动，可临时改用「模拟点击」，注意其副作用）\n");
            return false;
        }
        if (TaskItem.LAUNCH_DESKTOP.equals(mode)) {
            // keyevent 3 不会点亮屏幕，息屏/锁屏下等于空操作，先唤醒再回桌面
            su("input keyevent 224");
            sleep(300);
            su("input keyevent 3");
            sleep(800);
            if (!isLauncherForeground()) {
                log.append("返回桌面未确认，仍继续启动 ").append(pkg).append('\n');
            } else {
                log.append("已返回桌面\n");
            }
        }
        if (TaskItem.LAUNCH_WAIT.equals(mode)) {
            Result start = su("am start -W --user " + currentUserId() + " -n " + resolved, SU_TIMEOUT_WAIT_SEC);
            if (start.timeout) {
                log.append("等待界面显示超时（界面可能已出现）：").append(resolved).append('\n');
                return false;
            }
            // am start -W 在 Status: timeout / Warning 时退出码仍可能是 0，必须看输出才靠谱
            boolean ok = start.code == 0 && start.out.contains("Status: ok");
            log.append(ok ? ("已等待界面显示并打开 " + resolved + "\n")
                    : ("启动失败，命令返回错误：" + start.out.trim() + "\n"));
            return ok;
        }
        Result start = su("am start --user " + currentUserId() + " -n " + resolved);
        boolean ok = start.code == 0 && !looksLikeFailure(start.out);
        if (TaskItem.LAUNCH_DESKTOP.equals(mode)) {
            log.append(ok ? ("已返回桌面并打开 " + resolved + "\n")
                    : ("启动失败，命令返回错误：" + resolved + "\n"));
        } else {
            log.append(ok ? ("已直接打开 " + resolved + "\n")
                    : ("启动失败，命令返回错误：" + resolved + "\n"));
        }
        return ok;
    }

    /**
     * 模拟点击启动：monkey 拉起 Launcher Activity，失败再按 resolved 组件启动。
     * monkey 会顺带注入触摸/导航事件，个别 ROM（实测 HyperOS）会因此打开系统的
     * 「自动旋转屏幕」开关，所以只作为兼容性兜底，不是默认方式。
     */
    private static boolean launchByMonkey(String pkg, StringBuilder log) {
        // monkey 没有 --user 选项：带上会直接打印用法并退出（真机上表现为永远走兜底）
        Result monkey = su("monkey -p " + pkg
                + " -c android.intent.category.LAUNCHER 1");
        // monkey 找不到 Activity 时也可能退出码为 0，只看输出里的「Events injected」才算真启动
        if (!monkey.timeout && monkey.code == 0 && monkey.out.contains("Events injected")) {
            log.append("已通过模拟点击打开 ").append(pkg)
                    .append("（部分机型会同时开启系统「自动旋转屏幕」）\n");
            return true;
        }
        String resolved = resolveLauncherActivity(pkg);
        if (resolved != null) {
            Result start = su("am start --user " + currentUserId() + " -n " + resolved);
            boolean ok = start.code == 0 && !looksLikeFailure(start.out);
            log.append(ok ? ("模拟点击未成功，已改用直接打开 " + resolved + "\n")
                    : ("启动失败，命令返回错误：" + resolved + "\n"));
            return ok;
        }
        log.append("无法解析启动 Activity：").append(pkg).append('\n');
        return false;
    }

    private static String normalizeMode(String launchMode) {
        if (launchMode == null) return TaskItem.LAUNCH_COMPONENT;
        switch (launchMode) {
            case TaskItem.LAUNCH_WAIT:
            case TaskItem.LAUNCH_MONKEY:
            case TaskItem.LAUNCH_DESKTOP:
            case TaskItem.LAUNCH_COMPONENT:
                return launchMode;
            default:
                return TaskItem.LAUNCH_COMPONENT;
        }
    }

    private static boolean looksLikeFailure(String output) {
        if (output == null) return true;
        String t = output.toLowerCase(Locale.ROOT);
        return t.contains("error:") || t.contains("exception") || t.contains("activity not started")
                || t.contains("unable to resolve");
    }

    /** 包名白名单：只允许系统包名的合法字符，避免拼进 shell 时被注入 */
    private static boolean isValidPackage(String pkg) {
        return pkg != null && pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*");
    }

    /** 当前用户（工作资料/分身会各自不同），am/monkey 都按它指定 --user */
    private static int currentUserId() {
        return android.os.Process.myUserHandle().hashCode();
    }

    private static boolean isLauncherForeground() {
        String fg = foregroundPackage();
        if (fg.isEmpty()) return false;
        Result r = su("cmd package resolve-activity --brief --user " + currentUserId()
                + " -a android.intent.action.MAIN -c android.intent.category.HOME");
        if (!r.timeout && r.code == 0) {
            for (String line : r.out.split("\n")) {
                String l = line.trim();
                if (l.contains("/") && l.startsWith(fg)) {
                    return true;
                }
            }
        }
        // 解析不出桌面组件时退回宽松判断：常见桌面包名后缀
        return fg.contains("launcher") || fg.contains("home");
    }

    /**
     * 自动解锁：钩子广播 → wm dismiss-keyguard → 上滑 + 密码。
     * 三种都失败时直接返回 false，不做等待。
     */
    public static boolean unlock(Context context, Config config, StringBuilder log) {
        su("input keyevent 224");
        sleep(800);
        log.append("已点亮屏幕\n");

        // 1. 交给 SystemUI 内的钩子直接收起 Keyguard
        try {
            Intent intent = new Intent(ACTION_DISMISS);
            intent.setPackage(SYSTEMUI_PKG);
            context.sendBroadcast(intent);
            log.append("已向系统界面发送请求，请其收起锁屏\n");
        } catch (Throwable t) {
            log.append("请求发送失败：").append(t).append('\n');
        }
        sleep(1500);
        if (!isLocked()) {
            log.append("系统界面已收起锁屏\n");
            return true;
        }

        // 2. 系统命令兜底
        su("wm dismiss-keyguard");
        sleep(1200);
        if (!isLocked()) {
            log.append("已通过系统命令收起锁屏\n");
            return true;
        }

        // 3. 上滑 + 密码兜底
        int[] size = screenSize();
        int startX = size[0] / 2;
        int startY = size[1] * SLIDE_START_PERCENT / 100;
        int endY = size[1] * SLIDE_END_PERCENT / 100;
        log.append("屏幕 ").append(size[0]).append('x').append(size[1])
                .append("，自 (").append(startX).append(',').append(startY)
                .append(") 上滑至 (").append(startX).append(',').append(endY).append(")\n");
        su("input swipe " + startX + " " + startY + " " + startX + " " + endY + " " + SLIDE_DURATION_MS);
        sleep(1000);
        String pwd = config.password();
        if (!TextUtils.isEmpty(pwd)) {
            su("input text " + pwd);
            sleep(800);
            su("input keyevent 66");
            sleep(1500);
        }
        if (!isLocked()) {
            log.append("已通过密码完成解锁\n");
            return true;
        }
        log.append("自动解锁未成功，锁屏仍处于锁定状态，需等待手动解锁\n");
        return false;
    }

    /** su 是否可用（只做一次轻量探测） */
    public static boolean suAvailable() {
        Result r = su("id");
        return r.code == 0 && r.out.contains("uid=0");
    }

    public static boolean isLocked() {
        // 不同 ROM 把锁屏状态打在不同的 dumpsys 段里：AOSP / HyperOS 只在 `dumpsys window` 里给
        // isKeyguardShowing，部分机型只在 `dumpsys window policy` 里给 mKeyguardShowing。
        // 实测 HyperOS 3（Android 15）的 `dumpsys window policy` 根本没有 isKeyguardShowing 这一行，
        // 旧实现拿到空输出后按「锁着」兜底，结果明明已经解锁也一律走「等手动解锁」分支，永远不直启。
        Boolean byWindow = readKeyguard("dumpsys window | grep -m1 isKeyguardShowing=");
        if (byWindow != null) {
            return byWindow;
        }
        Boolean byPolicy = readKeyguard("dumpsys window policy | grep -m1 -E 'isKeyguardShowing=|mKeyguardShowing=|mShowingLockscreen='");
        if (byPolicy != null) {
            return byPolicy;
        }
        // 两处都拿不到（su 失败 / 命令超时 / 段被裁掉）时按「锁着」处理更安全：
        // 宁可多走一次解锁流程，也不要盲启应用
        return true;
    }

    /** 读一处锁屏状态；拿不到结果时返回 null，交给下一种探测方式 */
    private static Boolean readKeyguard(String cmd) {
        Result r = su(cmd);
        if (r.timeout) {
            return null;
        }
        String out = r.out.trim();
        if (out.isEmpty()) {
            return null;
        }
        if (out.contains("=true")) {
            return Boolean.TRUE;
        }
        if (out.contains("=false")) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * 执行一条 su 命令。读流放在独立线程，主线程只看超时，因此命令卡住不会把调用方永久阻塞。
     */
    public static Result su(String command) {
        return su(command, SU_TIMEOUT_SEC);
    }

    public static Result su(String command, int timeoutSec) {
        final Result r = new Result();
        Process process = null;
        final StringBuilder sb = new StringBuilder();
        try {
            process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
            final Process p = process;
            java.util.concurrent.Future<?> reading = SU_READER_POOL.submit(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (sb) {
                            sb.append(line).append('\n');
                        }
                    }
                } catch (Throwable ignored) {
                    // 进程被杀时读流会抛异常，输出已拿到的部分即可
                }
            });

            if (!process.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                r.timeout = true;
                r.code = -2;
                synchronized (sb) {
                    r.out = sb.toString();
                }
                return r;
            }
            try {
                reading.get(1500, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                // 读线程没来得及收尾，用已经读到的部分
            }
            r.code = process.exitValue();
            synchronized (sb) {
                r.out = sb.toString();
            }
        } catch (Exception e) {
            r.code = -1;
            r.out = "执行失败: " + e;
        } finally {
            if (process != null && process.isAlive()) {
                try {
                    process.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
        return r;
    }

    private static boolean hasPackage(String output, String pkg) {
        if (output == null) {
            return false;
        }
        String[] lines = output.split("\n");
        for (String line : lines) {
            if (line.trim().equals("package:" + pkg)) {
                return true;
            }
        }
        return false;
    }

    private static int[] screenSize() {
        Result r = su("wm size");
        int width = 1080;
        int height = 2400;
        String[] lines = r.out.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            int colon = line.indexOf(':');
            String size = colon >= 0 ? line.substring(colon + 1).trim() : line;
            int x = size.indexOf('x');
            if (x > 0) {
                try {
                    width = Integer.parseInt(size.substring(0, x).trim());
                    height = Integer.parseInt(size.substring(x + 1).trim());
                    break;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new int[]{width, height};
    }

    private static String resolveLauncherActivity(String pkg) {
        if (!isValidPackage(pkg)) return null;
        // -a MAIN 不能省：只给 category 时部分 ROM/AOSP 解析不到入口；--user 保证多用户下解析到同一用户
        Result r = su("cmd package resolve-activity --brief --user " + currentUserId()
                + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " + pkg);
        if (r.timeout || r.code != 0 || r.out.isEmpty()) {
            return null;
        }
        String[] lines = r.out.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.startsWith(pkg + "/") && !line.contains(" ")) {
                return line;
            }
        }
        return null;
    }

    /**
     * 当前拿到焦点的窗口所属包名；读不到时返回空串。
     * 用于判断「自动锁屏」前用户是否已经切到别的界面，避免把用户正在用的 App 关掉。
     */
    public static String foregroundPackage() {
        Result r = su("dumpsys window | grep -m1 mCurrentFocus=");
        if (r.timeout || r.out.isEmpty()) {
            return "";
        }
        String line = r.out.trim();
        int slash = line.indexOf('/');
        if (slash < 0) {
            return "";
        }
        int start = line.lastIndexOf(' ', slash);
        if (start < 0) {
            return "";
        }
        return line.substring(start + 1, slash).trim();
    }

    /** 熄屏并立即上锁（SLEEP 键），只有 root 下才有效 */
    public static boolean lockScreen(StringBuilder log) {
        Result r = su("input keyevent 223");
        if (r.timeout || r.code != 0) {
            log.append("熄屏锁定失败：").append(r.out.trim()).append('\n');
            return false;
        }
        return true;
    }

    public static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date());
    }

    public static void notifyManualUnlock(Context context, final int waitSec) {
        // 通知只是附带提示：createNotificationChannel / notify 都是会跟系统服务排队、可能长时间不返回的
        // binder 调用（真机上实测过一次卡住约 3 分钟），放在执行线程里会把整条任务链一起拖死。
        // 因此一律丢到独立线程做尽力而为的投递，主流程立刻继续。
        final Context app = context.getApplicationContext();
        NOTIFY_POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm == null) {
                        return;
                    }
                    ensureChannel(nm);
                    Notification.Builder builder = new Notification.Builder(app, CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                            .setContentTitle("请手动解锁")
                            .setContentText("解锁后 " + waitSec + " 秒内将启动应用")
                            .setAutoCancel(true);
                    nm.notify(2002, builder.build());
                } catch (Throwable ignored) {
                    // 通知失败不影响主流程
                }
            }
        });
    }

    public static void notifyFailure(Context context, final String text) {
        final Context app = context.getApplicationContext();
        NOTIFY_POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm == null) {
                        return;
                    }
                    ensureChannel(nm);
                    String[] lines = text.split("\n");
                    String last = lines.length > 0 ? lines[lines.length - 1] : "本次执行未成功";
                    Notification.Builder builder = new Notification.Builder(app, CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.ic_dialog_alert)
                            .setContentTitle("本次执行未成功")
                            .setContentText(last)
                            .setAutoCancel(true);
                    nm.notify(2001, builder.build());
                } catch (Throwable ignored) {
                    // 通知失败不影响主流程
                }
            }
        });
    }

    /** 通知渠道只建一次，避免每次失败都走一遍 binder */
    private static void ensureChannel(NotificationManager nm) {
        if (channelReady) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "AppTimer", NotificationManager.IMPORTANCE_HIGH);
        nm.createNotificationChannel(channel);
        channelReady = true;
    }
}
