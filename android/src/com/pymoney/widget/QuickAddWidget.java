package com.pymoney.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import com.pymoney.R;
import com.pymoney.ui.EditActivity;

/** 桌面小组件：只显示提示文字，不碰账本数据；点一下进「记一笔」后再验证指纹。 */
public class QuickAddWidget extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        render(context, manager, ids);
    }

    public static void refresh(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        ComponentName name = new ComponentName(context, QuickAddWidget.class);
        int[] ids = manager.getAppWidgetIds(name);
        if (ids.length > 0) {
            render(context.getApplicationContext(), manager, ids);
        }
    }

    private static void render(Context context, AppWidgetManager manager, int[] ids) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_quick_add);
        // 桌面是锁屏之外谁都能看的地方：这里不读库、不显示任何金额
        views.setTextViewText(R.id.widget_sub, context.getString(R.string.widget_hint));

        Intent intent = new Intent(context, EditActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        views.setOnClickPendingIntent(R.id.widget_root,
                PendingIntent.getActivity(context, 0, intent, flags));

        for (int id : ids) {
            manager.updateAppWidget(id, views);
        }
    }
}
