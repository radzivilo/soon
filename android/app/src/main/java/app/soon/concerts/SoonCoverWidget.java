package app.soon.concerts;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;

/** Тот же виджет крупно для внешнего экрана Galaxy Z Flip (Flex Window). */
public class SoonCoverWidget extends AppWidgetProvider {
    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) mgr.updateAppWidget(id, SoonWidget.build(ctx, R.layout.widget_cover));
    }
}
