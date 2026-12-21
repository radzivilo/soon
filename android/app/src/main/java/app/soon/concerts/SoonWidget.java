package app.soon.concerts;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.RemoteViews;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Виджет «Ближайший концерт»: сколько осталось, артист, зал. Тот же виджет крупно — на внешний экран Flip. */
public class SoonWidget extends AppWidgetProvider {

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) mgr.updateAppWidget(id, build(ctx, R.layout.widget_home));
    }

    /** Обновить все виджеты — после синхронизации и когда меняются планы. */
    public static void updateAll(Context ctx) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
            for (int id : mgr.getAppWidgetIds(new ComponentName(ctx, SoonWidget.class)))
                mgr.updateAppWidget(id, build(ctx, R.layout.widget_home));
            for (int id : mgr.getAppWidgetIds(new ComponentName(ctx, SoonCoverWidget.class)))
                mgr.updateAppWidget(id, build(ctx, R.layout.widget_cover));
        } catch (Exception ignored) { }
    }

    static RemoteViews build(Context ctx, int layout) {
        SharedPreferences p = Engine.prefs(ctx);
        boolean ru = Locale.getDefault().getLanguage().matches("ru|uk|be|kk");
        RemoteViews v = new RemoteViews(ctx.getPackageName(), layout);
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
        long now = System.currentTimeMillis();

        JSONObject best = null;
        long bestT = Long.MAX_VALUE;
        boolean going = false;
        // 1) концерты, на которые идёшь; 2) иначе ближайший концерт твоих артистов
        for (int pass = 0; pass < 2 && best == null; pass++) {
            JSONArray list = Engine.arr(p.getString(pass == 0 ? "goingEv" : "events", "[]"));
            for (int i = 0; i < list.length(); i++) {
                JSONObject e = list.optJSONObject(i);
                if (e == null || (pass == 1 && e.optInt("vf") == 1)) continue;
                long t;
                try { t = f.parse(e.optString("d")).getTime(); } catch (Exception ex) { continue; }
                if (t < now - 3 * 3600000L || t >= bestT) continue;
                best = e; bestT = t; going = pass == 0;
            }
        }

        int fresh = 0;
        JSONArray ev = Engine.arr(p.getString("events", "[]"));
        for (int i = 0; i < ev.length(); i++) {
            JSONObject e = ev.optJSONObject(i);
            if (e != null && now - e.optLong("fs", 0) < 7L * 86400000L && e.optLong("fs", 0) > 0) fresh++;
        }
        v.setTextViewText(R.id.w_new, ru ? "+" + fresh + " " + plural(fresh, "новый", "новых", "новых") : "+" + fresh + " new");
        v.setViewVisibility(R.id.w_new, fresh > 0 ? View.VISIBLE : View.GONE);

        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (best == null) {
            v.setTextViewText(R.id.w_kicker, ru ? "Пока ничего" : "Nothing yet");
            v.setTextViewText(R.id.w_count, "—");
            v.setTextViewText(R.id.w_artist, ru ? "Пришлём, как только твои артисты объявят концерт" : "We'll tell you when your artists announce a show");
            v.setTextViewText(R.id.w_where, "");
        } else {
            Calendar a = Calendar.getInstance(), b = Calendar.getInstance();
            b.setTimeInMillis(bestT);
            int days = daysBetween(a, b);
            String count;
            if (days <= 0) count = ru ? "Сегодня" : "Today";
            else if (days == 1) count = ru ? "Завтра" : "Tomorrow";
            else count = ru ? days + " " + plural(days, "день", "дня", "дней") : days + " days";
            v.setTextViewText(R.id.w_kicker, going ? (ru ? "Ты идёшь" : "You're going") : (ru ? "Ближайший концерт" : "Next concert"));
            v.setTextViewText(R.id.w_count, count);
            v.setTextViewText(R.id.w_artist, best.optString("a"));
            String time = best.optBoolean("noTime") ? "" : String.format(Locale.US, ", %02d:%02d", b.get(Calendar.HOUR_OF_DAY), b.get(Calendar.MINUTE));
            String[] mon = ru ? new String[]{"января","февраля","марта","апреля","мая","июня","июля","августа","сентября","октября","ноября","декабря"}
                    : new String[]{"Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec"};
            String date = ru ? b.get(Calendar.DAY_OF_MONTH) + " " + mon[b.get(Calendar.MONTH)] : mon[b.get(Calendar.MONTH)] + " " + b.get(Calendar.DAY_OF_MONTH);
            v.setTextViewText(R.id.w_where, best.optString("v") + " · " + date + time);
            open.putExtra("soon_event", best.optString("id"));
        }
        PendingIntent pi = PendingIntent.getActivity(ctx, layout, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(R.id.w_root, pi);
        return v;
    }

    private static int daysBetween(Calendar a, Calendar b) {
        Calendar x = (Calendar) a.clone(), y = (Calendar) b.clone();
        for (Calendar c : new Calendar[]{x, y}) { c.set(Calendar.HOUR_OF_DAY, 12); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0); }
        return (int) Math.round((y.getTimeInMillis() - x.getTimeInMillis()) / 86400000.0);
    }

    private static String plural(int n, String one, String few, String many) {
        int m10 = n % 10, m100 = n % 100;
        if (m10 == 1 && m100 != 11) return one;
        if (m10 >= 2 && m10 <= 4 && (m100 < 10 || m100 >= 20)) return few;
        return many;
    }
}
