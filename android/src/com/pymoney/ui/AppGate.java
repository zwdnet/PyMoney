package com.pymoney.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.DialogInterface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.pymoney.R;
import com.pymoney.core.CryptoState;
import com.pymoney.db.AppDb;

/**
 * App 门禁：冷启动、以及每次从后台回到前台，都要先验证指纹才能看账本。
 * 指纹失败或本机不可用（换机、系统删光指纹）时退回口令——这是保留的应急后路。
 * 明文库不设门；页面之间跳转不算「回前台」，不会反复弹。
 */
public final class AppGate implements Application.ActivityLifecycleCallbacks {

    private static AppGate instance;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private int resumed;
    /** 冷启动也算一次「从外面进来」 */
    private boolean background = true;
    /** 安全页主动重新验证成功后要刷一次界面 */
    private Runnable afterUnlock;
    /** 系统文件选择器这种短暂离开，回来时不算「回前台」 */
    private boolean skipNextGate;

    private final Runnable markBackground = new Runnable() {
        @Override
        public void run() {
            if (resumed == 0) {
                background = true;
            }
        }
    };

    public static void install(Application app) {
        if (instance == null) {
            instance = new AppGate();
            app.registerActivityLifecycleCallbacks(instance);
        }
    }

    /**
     * 在 startActivityForResult 之前调：系统「另存为 / 打开文件」选择器会让本页 stop 几秒，
     * 回来时若当成回前台重新 lock，onActivityResult 里就会看到「账本已加密」而导出失败。
     */
    public static void suspendOnce() {
        if (instance != null) {
            instance.skipNextGate = true;
        }
    }

    /** 安全页里主动「重新验证」时用 */
    public static void reverify(Activity activity, Runnable onSuccess) {
        if (instance != null) {
            instance.afterUnlock = onSuccess;
            instance.open(activity);
        }
    }

    @Override
    public void onActivityResumed(Activity activity) {
        ui.removeCallbacks(markBackground);
        resumed++;
        if (skipNextGate) {
            skipNextGate = false;
            background = false;
            return;                     // 系统选择器返回，不算回前台
        }
        if (background) {
            background = false;
            open(activity);
        }
    }

    @Override
    public void onActivityStopped(Activity activity) {
        resumed--;
        if (resumed <= 0) {
            resumed = 0;
            // Activity 之间切换会短暂 stop，给它一点宽限，别把页内跳转当成回前台
            ui.postDelayed(markBackground, 400);
        }
    }

    private void open(final Activity activity) {
        CryptoState crypto = AppDb.get(activity).crypto();
        if (!crypto.encrypted()) {
            return;
        }
        final Runnable done = afterUnlock;
        afterUnlock = null;
        // 回前台一律重新锁上，强制再验一次
        crypto.lock();
        if (Build.VERSION.SDK_INT >= 28 && BioUnlock.enabled(activity)) {
            BioUnlock.unlock(activity, new BioUnlock.Result() {
                @Override
                public void ok() {
                    if (done != null) {
                        done.run();
                    }
                }

                @Override
                public void fail(String message) {
                    // 完整错误写进口令框的说明里，Toast 会把长原文截断，真机上根本看不清
                    askPassphrase(activity, done, message);
                }
            });
        } else {
            askPassphrase(activity, done, null);
        }
    }

    /** 指纹不可用时的应急后路；这个框不可取消，不输对口令进不去 */
    private void askPassphrase(final Activity activity, final Runnable done, String detail) {
        final EditText input = new EditText(activity);
        input.setHint(R.string.gate_pass_hint);
        CheckBox show = Ui.maskToggle(activity, input);
        int pad = Ui.dp(activity, 20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        box.addView(show);
        String message = activity.getString(R.string.gate_message);
        if (detail != null && detail.length() > 0) {
            message = message + "\n\n指纹失败原因：" + detail;
        }
        new AlertDialog.Builder(activity)
                .setTitle(R.string.gate_title)
                .setMessage(message)
                .setView(box)
                .setPositiveButton(R.string.gate_unlock,
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                String text = input.getText().toString();
                                if (text.length() == 0
                                        || !AppDb.get(activity).crypto().unlock(text)) {
                                    Ui.toast(activity, activity.getString(R.string.gate_wrong));
                                    askPassphrase(activity, done, detail);
                                    return;
                                }
                                if (done != null) {
                                    done.run();
                                }
                                maybeEnroll(activity);
                            }
                        })
                .setCancelable(false)
                .show();
    }

    /** 第一次靠口令进来后，设备有指纹就顺手开一次，以后打开 App 按指纹即可 */
    private void maybeEnroll(final Activity activity) {
        if (Build.VERSION.SDK_INT < 28 || !BioUnlock.supported(activity)
                || BioUnlock.enabled(activity)) {
            return;
        }
        BioUnlock.enroll(activity, new BioUnlock.Result() {
            @Override
            public void ok() {
                Ui.toast(activity, activity.getString(R.string.gate_enrolled));
            }

            @Override
            public void fail(String message) {
                // 开通失败不挡着用账本，下次进来还会再试
                Ui.toast(activity, message);
            }
        });
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
    }

    @Override
    public void onActivityStarted(Activity activity) {
    }

    @Override
    public void onActivityPaused(Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
    }
}
