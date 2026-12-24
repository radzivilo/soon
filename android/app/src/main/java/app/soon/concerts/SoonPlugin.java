package app.soon.concerts;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.CalendarContract;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;

@CapacitorPlugin(
    name = "Soon",
    permissions = { @Permission(alias = "notifications", strings = { "android.permission.POST_NOTIFICATIONS" }) }
)
public class SoonPlugin extends Plugin {

    static volatile String pendingEvent = null;
    private static SoonPlugin instance;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    @Override
    public void load() {
        instance = this;
        Engine.ensureChannel(getContext());
    }

    static void notifyOpenEvent() {
        SoonPlugin p = instance;
        if (p != null && pendingEvent != null) {
            JSObject o = new JSObject();
            o.put("id", pendingEvent);
            pendingEvent = null;
            p.notifyListeners("openEvent", o, true);
        }
    }

    private JSObject state() {
        SharedPreferences p = Engine.prefs(getContext());
        JSObject o = new JSObject();
        o.put("lfUser", p.getString("lfUser", ""));
        o.put("lfKey", p.getString("lfKey", ""));
        o.put("lbUser", p.getString("lbUser", ""));
        o.put("tmKey", p.getString("tmKey", ""));
        o.put("tmBuiltin", !BuildConfig.TM_KEY.trim().isEmpty());
        o.put("slKey", p.getString("slKey", ""));
        o.put("city", p.getString("city", "Мадрид"));
        o.put("lat", Double.longBitsToDouble(p.getLong("lat", Double.doubleToLongBits(40.4168))));
        o.put("lon", Double.longBitsToDouble(p.getLong("lon", Double.doubleToLongBits(-3.7038))));
        o.put("radius", p.getInt("radius", 600));
        o.put("quiet", p.getBoolean("quiet", true));
        o.put("notify", p.getBoolean("notify", true));
        o.put("lastSync", p.getLong("lastSync", 0));
        o.put("lastError", p.getString("lastError", ""));
        o.put("syncing", Engine.running.get());
        o.put("progress", p.getString("progress", ""));
        o.put("metro", p.contains("metro") ? p.getString("metro", "") : Disco.metroFor(p.getString("city", "Мадрид")));
        o.put("discoTs", p.getLong("discoTs", 0));
        o.put("discoError", p.getString("discoError", ""));
        try {
            o.put("artists", new JSArray(p.getString("artists", "[]")));
            o.put("events", new JSArray(p.getString("events", "[]")));
            o.put("recs", new JSArray(p.getString("recs", "[]")));
            o.put("inbox", new JSArray(p.getString("inbox", "[]")));
            o.put("manual", new JSArray(p.getString("manual", "[]")));
            o.put("muted", new JSArray(p.getString("muted", "[]")));
            o.put("disco", new JSArray(p.getString("disco", "[]")));
            o.put("venues", new JSArray(p.getString("venues", "[]")));
            o.put("venuesF", new JSArray(p.getString("venuesF", "[]")));
            o.put("nope", new JSArray(p.getString("nope", "[]")));
            o.put("going", new JSArray(p.getString("going", "[]")));
        } catch (Exception ignored) { }
        boolean granted = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(getContext(), "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        o.put("notifGranted", granted);
        if (pendingEvent != null) { o.put("openEvent", pendingEvent); pendingEvent = null; }
        return o;
    }

    @PluginMethod
    public void getState(PluginCall call) {
        call.resolve(state());
    }

    @PluginMethod
    public void setSettings(PluginCall call) {
        SharedPreferences.Editor e = Engine.prefs(getContext()).edit();
        for (String k : new String[] { "lfUser", "lfKey", "lbUser", "tmKey", "city", "slKey" }) {
            if (call.getData().has(k)) e.putString(k, call.getString(k, "").trim());
        }
        if (call.getData().has("lbUser")) e.putLong("simTs", 0).putBoolean("discoForce", true);
        if (call.getData().has("lat")) e.putLong("lat", Double.doubleToLongBits(call.getDouble("lat", 40.4168)));
        if (call.getData().has("lon")) e.putLong("lon", Double.doubleToLongBits(call.getDouble("lon", -3.7038)));
        if (call.getData().has("radius")) e.putInt("radius", call.getInt("radius", 600));
        if (call.getData().has("quiet")) e.putBoolean("quiet", call.getBoolean("quiet", true));
        if (call.getData().has("notify")) e.putBoolean("notify", call.getBoolean("notify", true));
        if (call.getData().has("manual")) e.putString("manual", call.getData().optJSONArray("manual") != null ? call.getData().optJSONArray("manual").toString() : "[]");
        if (call.getData().has("muted")) e.putString("muted", call.getData().optJSONArray("muted") != null ? call.getData().optJSONArray("muted").toString() : "[]");
        for (String k : new String[] { "nope", "going", "goingEv" }) {
            if (call.getData().has(k)) e.putString(k, call.getData().optJSONArray(k) != null ? call.getData().optJSONArray(k).toString() : "[]");
        }
        if (call.getData().has("metro")) { e.putString("metro", call.getString("metro", "")); e.putBoolean("discoForce", true); }
        if (call.getData().has("venuesF")) {
            SharedPreferences p = Engine.prefs(getContext());
            org.json.JSONArray nw = call.getData().optJSONArray("venuesF");
            if (nw == null) nw = new org.json.JSONArray();
            org.json.JSONObject ts = Engine.obj(p.getString("vfTs", "{}"));
            java.util.Set<String> old = new java.util.HashSet<>();
            org.json.JSONArray oa = Engine.arr(p.getString("venuesF", "[]"));
            for (int i = 0; i < oa.length(); i++) old.add(oa.optString(i));
            try { for (int i = 0; i < nw.length(); i++) if (!old.contains(nw.optString(i))) ts.put(nw.optString(i), System.currentTimeMillis()); } catch (Exception ignored) { }
            e.putString("venuesF", nw.toString()).putString("vfTs", ts.toString()).putBoolean("discoForce", true);
        }
        if (call.getData().has("inbox")) e.putString("inbox", call.getData().optJSONArray("inbox") != null ? call.getData().optJSONArray("inbox").toString() : "[]");
        e.apply();
        if (call.getData().has("goingEv") || call.getData().has("events")) SoonWidget.updateAll(getContext());
        call.resolve(state());
    }

    @PluginMethod
    public void syncNow(PluginCall call) {
        if (Engine.running.get()) { call.resolve(state()); return; }
        exec.execute(() -> {
            try {
                Engine.sync(getContext(), false);
                call.resolve(state());
            } catch (Exception ex) {
                JSObject o = state();
                o.put("lastError", String.valueOf(ex.getMessage()));
                call.resolve(o);
            }
        });
    }

    @PluginMethod
    public void tripSearch(PluginCall call) {
        exec.execute(() -> {
            try {
                org.json.JSONObject r = Trip.search(Engine.prefs(getContext()), call.getDouble("lat", 0.0), call.getDouble("lon", 0.0),
                        call.getString("from", ""), call.getString("to", ""), call.getString("metro", ""));
                call.resolve(JSObject.fromJSONObject(r));
            } catch (Exception ex) {
                call.reject(String.valueOf(ex.getMessage()));
            }
        });
    }

    @PluginMethod
    public void requestNotifications(PluginCall call) {
        if (Build.VERSION.SDK_INT < 33 || getPermissionState("notifications") == PermissionState.GRANTED) {
            JSObject o = new JSObject();
            o.put("granted", true);
            call.resolve(o);
            return;
        }
        requestPermissionForAlias("notifications", call, "notifCallback");
    }

    @PermissionCallback
    private void notifCallback(PluginCall call) {
        JSObject o = new JSObject();
        o.put("granted", getPermissionState("notifications") == PermissionState.GRANTED);
        call.resolve(o);
    }

    @PluginMethod
    public void addToCalendar(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, call.getLong("start", 0L))
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, call.getLong("start", 0L) + 3 * 3600000L)
                .putExtra(CalendarContract.Events.TITLE, call.getString("title", ""))
                .putExtra(CalendarContract.Events.EVENT_LOCATION, call.getString("location", ""))
                .putExtra(CalendarContract.Events.DESCRIPTION, call.getString("url", ""));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Нет приложения календаря");
        }
    }
}
