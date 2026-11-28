package com.pymoney.ui;

import android.app.Activity;

import com.pymoney.db.AppDb;

/**
 * 需要看到明文的页面进门前的检查。
 *
 * 验证已经统一挪到 App 门禁（冷启动 / 每次回前台按指纹），这里不再弹任何口令框：
 * 能走到这一步，门禁已经保证库是解锁的。万一没解锁（例如用户刚点了「立即锁定」），
 * 只提示并挡住，不在这里重复要口令。
 */
public final class LockGate {

    /** 解锁完成（或者本来就不需要解锁）之后要做的事 */
    public interface Ready {
        void onReady();
    }

    private LockGate() {
    }

    /** 只要「解开」，不接力做什么 */
    public static void ensure(Activity activity) {
        ensure(activity, null);
    }

    public static void ensure(final Activity activity, final Ready ready) {
        if (AppDb.get(activity).crypto().unlocked()) {
            if (ready != null) {
                ready.onReady();
            }
        } else {
            Ui.toast(activity, "账本还没解锁，请重新验证指纹");
        }
    }

    /** 临时页面（桌面小组件拉起来的记一笔）才用：没解锁就关掉这一页回桌面 */
    public static void ensureOrFinish(final Activity activity, final Ready ready) {
        if (AppDb.get(activity).crypto().unlocked()) {
            if (ready != null) {
                ready.onReady();
            }
        } else {
            activity.finish();
        }
    }
}
