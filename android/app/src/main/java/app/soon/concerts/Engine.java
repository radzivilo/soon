package app.soon.concerts;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Вся работа с сетью и данными. Ничего не уходит на наш сервер:
 *  1. Last.fm  → топ артистов пользователя (туда же скробблит Pano Scrobbler из YouTube Music / Spotify);
 *  2. ручной список артистов (пузыри, поиск);
 *  3. Ticketmaster Discovery → концерты каждого артиста в радиусе от города;
 *  4. Last.fm artist.getSimilar → «Тебе может понравиться»;
 *  5. новые концерты → уведомление.
 * Результат лежит в SharedPreferences "soon" и отдаётся интерфейсу через SoonPlugin.getState().
 */
public class Engine {

    static final String PREFS = "soon";
    static final String CHANNEL = "announce";
    static final AtomicBoolean running = new AtomicBoolean(false);
    private static final String TM = "https://app.ticketmaster.com/discovery/v2/";
    private static final String LF = "https://ws.audioscrobbler.com/2.0/";
    private static long lastCall = 0;

    /** Свой ключ из настроек, иначе встроенный при сборке. */
    static String tmKey(SharedPreferences p) {
        String k = p.getString("tmKey", "").trim();
        return k.isEmpty() ? BuildConfig.TM_KEY.trim() : k;
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Полная синхронизация. background=true — из WorkManager. */
    static void sync(Context ctx, boolean background) throws Exception {
        if (!running.compareAndSet(false, true)) return;
        SharedPreferences p = prefs(ctx);
        try {
            p.edit().putBoolean("syncing", true).putString("progress", "").apply();
            String lfUser = p.getString("lfUser", "").trim();
            String lfKey = p.getString("lfKey", "").trim();
            String lbUser = p.getString("lbUser", "").trim();
            String tmKey = tmKey(p);
            if (tmKey.isEmpty()) throw new Exception("Нет ключа Ticketmaster");
            double lat = Double.longBitsToDouble(p.getLong("lat", Double.doubleToLongBits(40.4168)));
            double lon = Double.longBitsToDouble(p.getLong("lon", Double.doubleToLongBits(-3.7038)));
            int radius = p.getInt("radius", 600);

            // ---------- 1–2. Артисты
            LinkedHashMap<String, JSONObject> artists = new LinkedHashMap<>();
            JSONArray manual = arr(p.getString("manual", "[]"));
            for (int i = 0; i < manual.length(); i++) {
                String n = manual.optString(i);
                if (n.isEmpty()) continue;
                JSONObject a = new JSONObject().put("n", n).put("plays", 0).put("src", "manual");
                artists.put(key(n), a);
            }
            if (!lfUser.isEmpty() && !lfKey.isEmpty()) {
                progress(p, "Читаем Last.fm…");
                try {
                    addTop(artists, lfUser, lfKey, "12month", 100);
                    addTop(artists, lfUser, lfKey, "overall", 60);
                } catch (Exception ex) {
                    if (lbUser.isEmpty() && artists.isEmpty()) throw ex;
                }
            }
            if (!lbUser.isEmpty()) {
                progress(p, "Читаем ListenBrainz…");
                Taste.topArtists(artists, lbUser);
            }
            JSONArray artistArr = new JSONArray();
            for (JSONObject a : artists.values()) artistArr.put(a);

            // ---------- 3. Концерты
            JSONObject attrCache = obj(p.getString("attr", "{}"));
            JSONObject firstSeen = obj(p.getString("firstSeen", "{}"));
            boolean firstRun = p.getLong("lastSync", 0) == 0;
            List<JSONObject> events = new ArrayList<>();
            int i = 0;
            for (JSONObject a : artists.values()) {
                i++;
                progress(p, "Ищем концерты: " + i + " из " + artists.size());
                events.addAll(eventsFor(a.getString("n"), tmKey, lat, lon, radius, attrCache, false));
            }

            // ---------- 4. Похожие артисты
            List<JSONObject> recs = new ArrayList<>();
            if (artists.size() > 0) {
                progress(p, "Ищем похожих артистов…");
                JSONObject dzc = obj(p.getString("dz", "{}"));
                LinkedHashMap<String, String> similar = new LinkedHashMap<>(); // key → "name|похоже на X"
                int k = 0;
                for (JSONObject a : artists.values()) {
                    if (k++ >= 10) break;
                    try {
                        JSONArray sa = Taste.similar(dzc, a.getString("n"), 6, System.currentTimeMillis());
                        for (int j = 0; j < sa.length(); j++) {
                            String sn = sa.getJSONObject(j).optString("name");
                            String sk = key(sn);
                            if (sn.isEmpty() || artists.containsKey(sk) || similar.containsKey(sk)) continue;
                            similar.put(sk, sn + "|" + a.getString("n"));
                        }
                    } catch (Exception ignored) { }
                }
                int m = 0;
                p.edit().putString("dz", dzc.toString()).apply();
                for (String v : similar.values()) {
                    if (m++ >= 30) break;
                    String[] parts = v.split("\\|", 2);
                    for (JSONObject e : eventsFor(parts[0], tmKey, lat, lon, radius, attrCache, true)) {
                        e.put("like", parts[1]);
                        recs.add(e);
                    }
                }
            }

            // ---------- 4b. Маленькие залы, любимые залы и «Открытия» (Songkick + Last.fm + Deezer)
            long now = System.currentTimeMillis();
            boolean firstDisco = p.getLong("discoTs", 0) == 0;
            JSONObject vfTs = obj(p.getString("vfTs", "{}"));
            boolean discoDue = now - p.getLong("discoTs", 0) > 12L * 3600000L || p.getBoolean("discoForce", false);
            JSONArray skExtra = arr(p.getString("skExtra", "[]"));
            if (discoDue) {
                try {
                    Set<String> tmDays = new HashSet<>();
                    for (JSONObject e : events) tmDays.add(key(e.getString("a")) + "|" + e.optString("dl"));
                    Disco.Result dr = Disco.run(p, artists, tmDays);
                    skExtra = new JSONArray();
                    for (JSONObject e : dr.mine) skExtra.put(e);
                    for (JSONObject e : dr.venueEvents) skExtra.put(e);
                    SharedPreferences.Editor ed = p.edit().putString("skExtra", skExtra.toString())
                            .putString("venues", dr.venues.toString()).putLong("discoTs", now).putBoolean("discoForce", false).putString("discoError", "");
                    if (dr.disco.length() > 0 || artists.size() > 0) ed.putString("disco", dr.disco.toString());
                    ed.apply();
                    if (!firstRun && p.getBoolean("notify", true) && dr.disco.length() >= 3 && now - p.getLong("discoNotif", 0) > 7L * 86400000L) {
                        p.edit().putLong("discoNotif", now).apply();
                        notifyDisco(ctx, p, dr.disco);
                    } else if (p.getLong("discoNotif", 0) == 0) p.edit().putLong("discoNotif", now).apply();
                } catch (Exception ex) {
                    p.edit().putString("discoError", String.valueOf(ex.getMessage())).apply();
                }
            }
            for (int j = 0; j < skExtra.length(); j++) {
                JSONObject e = skExtra.optJSONObject(j);
                if (e != null && e.optLong("ts") > now - 86400000L) events.add(e);
            }

            // ---------- 5. Новое и уведомления
            Set<String> ids = new HashSet<>();
            JSONArray evArr = new JSONArray();
            List<JSONObject> fresh = new ArrayList<>();
            JSONArray muted = arr(p.getString("muted", "[]"));
            Set<String> mutedSet = new HashSet<>();
            for (int j = 0; j < muted.length(); j++) mutedSet.add(key(muted.optString(j)));
            for (JSONObject e : events) {
                String id = e.getString("id");
                if (!ids.add(id)) continue;
                if (!firstSeen.has(id)) {
                    firstSeen.put(id, now);
                    boolean sk = "sk".equals(e.optString("src"));
                    boolean quietNew = sk && (firstDisco || (e.optInt("vf") == 1 && now - vfTs.optLong(e.optString("v"), 0) < 13L * 3600000L));
                    if (!firstRun && !quietNew && !mutedSet.contains(key(e.getString("a")))) fresh.add(e);
                }
                e.put("fs", firstSeen.getLong(id));
                evArr.put(e);
            }
            JSONArray recArr = new JSONArray();
            for (JSONObject e : recs) {
                String id = e.getString("id");
                if (!ids.add(id)) continue;
                recArr.put(e);
            }
            // чистим старые отметки
            JSONObject fsKeep = new JSONObject();
            for (Iterator<String> it = firstSeen.keys(); it.hasNext(); ) {
                String id = it.next();
                if (ids.contains(id) || now - firstSeen.getLong(id) < 400L * 86400000L) fsKeep.put(id, firstSeen.getLong(id));
            }

            JSONArray inbox = arr(p.getString("inbox", "[]"));
            JSONArray newInbox = new JSONArray();
            for (JSONObject e : fresh) {
                newInbox.put(new JSONObject().put("e", e.getString("id")).put("t", e.getString("a") + " — " + e.getString("c"))
                        .put("x", e.optString("v") + ", " + e.optString("dl")).put("ts", now).put("u", 1).put("ic", "✦"));
            }
            for (int j = 0; j < inbox.length() && newInbox.length() < 60; j++) newInbox.put(inbox.get(j));

            p.edit()
                    .putString("artists", artistArr.toString())
                    .putString("events", evArr.toString())
                    .putString("recs", recArr.toString())
                    .putString("attr", attrCache.toString())
                    .putString("firstSeen", fsKeep.toString())
                    .putString("inbox", newInbox.toString())
                    .putLong("lastSync", now)
                    .putString("lastError", "")
                    .apply();

            if (p.getBoolean("notify", true)) notifyFresh(ctx, p, fresh, firstRun ? evArr.length() : -1);
            if (p.getBoolean("notify", true)) warmUp(ctx, p);
            SoonWidget.updateAll(ctx);
        } catch (Exception e) {
            p.edit().putString("lastError", String.valueOf(e.getMessage())).apply();
            throw e;
        } finally {
            p.edit().putBoolean("syncing", false).putString("progress", "").apply();
            running.set(false);
        }
    }

    private static void addTop(Map<String, JSONObject> artists, String user, String key, String period, int limit) throws Exception {
        JSONObject r = get(LF + "?method=user.gettopartists&format=json&period=" + period + "&limit=" + limit
                + "&user=" + enc(user) + "&api_key=" + enc(key));
        if (r.has("error")) throw new Exception("Last.fm: " + r.optString("message"));
        JSONArray a = r.getJSONObject("topartists").optJSONArray("artist");
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.getJSONObject(i);
            String n = x.optString("name");
            int plays = x.optInt("playcount");
            String k = key(n);
            if (n.isEmpty()) continue;
            JSONObject cur = artists.get(k);
            if (cur == null) {
                artists.put(k, new JSONObject().put("n", n).put("plays", plays).put("src", "lf").put("period", period));
            } else if ("12month".equals(period) || cur.optInt("plays") == 0) {
                cur.put("plays", Math.max(cur.optInt("plays"), plays));
                if ("manual".equals(cur.optString("src"))) cur.put("src", "manual+lf");
            }
        }
    }

    /** Концерты одного артиста: сначала находим его в Ticketmaster по точному имени, потом события рядом. */
    private static List<JSONObject> eventsFor(String name, String tmKey, double lat, double lon, int radius,
                                              JSONObject attrCache, boolean rec) {
        List<JSONObject> out = new ArrayList<>();
        try {
            String k = key(name);
            String attrId;
            if (attrCache.has(k)) {
                attrId = attrCache.getString(k);
            } else {
                attrId = "";
                JSONObject r = get(TM + "attractions.json?size=10&classificationName=music&locale=*&apikey=" + enc(tmKey) + "&keyword=" + enc(name));
                JSONObject emb = r.optJSONObject("_embedded");
                JSONArray at = emb == null ? null : emb.optJSONArray("attractions");
                if (at != null) for (int i = 0; i < at.length(); i++) {
                    JSONObject x = at.getJSONObject(i);
                    if (key(x.optString("name")).equals(k)) { attrId = x.optString("id"); break; }
                }
                attrCache.put(k, attrId);
            }
            if (attrId.isEmpty()) return out;
            JSONObject r = get(TM + "events.json?size=50&sort=date,asc&unit=km&locale=*&apikey=" + enc(tmKey)
                    + "&attractionId=" + enc(attrId) + "&latlong=" + lat + "," + lon + "&radius=" + radius);
            JSONObject emb = r.optJSONObject("_embedded");
            JSONArray ev = emb == null ? null : emb.optJSONArray("events");
            if (ev == null) return out;
            Set<String> seenDay = new HashSet<>();
            for (int i = 0; i < ev.length(); i++) {
                JSONObject e = ev.getJSONObject(i);
                JSONObject dates = e.optJSONObject("dates");
                if (dates == null) continue;
                String status = dates.optJSONObject("status") != null ? dates.getJSONObject("status").optString("code") : "";
                if ("cancelled".equals(status)) continue;
                JSONObject start = dates.optJSONObject("start");
                if (start == null || start.optString("localDate").isEmpty()) continue;
                String date = start.getString("localDate");
                String time = start.optString("localTime", "");
                JSONObject venue = null;
                JSONObject eEmb = e.optJSONObject("_embedded");
                if (eEmb != null && eEmb.optJSONArray("venues") != null && eEmb.getJSONArray("venues").length() > 0)
                    venue = eEmb.getJSONArray("venues").getJSONObject(0);
                String vName = venue != null ? venue.optString("name") : "";
                // один концерт часто продаётся несколькими событиями (VIP, пакеты) — оставляем одно на день и площадку
                if (!seenDay.add(date + "|" + vName)) continue;
                JSONObject o = new JSONObject();
                o.put("id", e.getString("id"));
                o.put("a", name);
                o.put("title", e.optString("name"));
                o.put("d", date + "T" + (time.length() >= 5 ? time.substring(0, 5) : "20:00"));
                o.put("noTime", time.isEmpty());
                o.put("dl", date);
                o.put("url", e.optString("url"));
                o.put("v", vName);
                if (venue != null) {
                    o.put("c", venue.optJSONObject("city") != null ? venue.getJSONObject("city").optString("name") : "");
                    o.put("cc", venue.optJSONObject("country") != null ? venue.getJSONObject("country").optString("countryCode") : "");
                    JSONObject loc = venue.optJSONObject("location");
                    if (loc != null) {
                        o.put("lat", loc.optString("latitude"));
                        o.put("lon", loc.optString("longitude"));
                    }
                    o.put("addr", venue.optJSONObject("address") != null ? venue.getJSONObject("address").optString("line1") : "");
                } else o.put("c", "");
                JSONArray pr = e.optJSONArray("priceRanges");
                if (pr != null && pr.length() > 0) {
                    JSONObject x = pr.getJSONObject(0);
                    if (x.has("min")) o.put("min", x.optDouble("min")).put("cur", x.optString("currency"));
                }
                JSONObject sales = e.optJSONObject("sales");
                if (sales != null) {
                    JSONObject pub = sales.optJSONObject("public");
                    if (pub != null) o.put("sale", pub.optString("startDateTime"));
                    JSONArray pre = sales.optJSONArray("presales");
                    if (pre != null && pre.length() > 0) o.put("presale", pre.getJSONObject(0).optString("startDateTime"));
                }
                JSONArray cl = e.optJSONArray("classifications");
                if (cl != null && cl.length() > 0) {
                    JSONObject g = cl.getJSONObject(0).optJSONObject("genre");
                    JSONObject sg = cl.getJSONObject(0).optJSONObject("subGenre");
                    o.put("genre", (g != null ? g.optString("name") : "") + "|" + (sg != null ? sg.optString("name") : ""));
                }
                if ("rescheduled".equals(status)) o.put("resched", true);
                if (rec) o.put("other", 1);
                out.add(o);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static void notifyFresh(Context ctx, SharedPreferences p, List<JSONObject> fresh, int firstRunCount) throws JSONException {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            return;
        ensureChannel(ctx);
        NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        boolean quiet = p.getBoolean("quiet", true) && (h >= 23 || h < 9);
        if (fresh.isEmpty()) return;
        boolean ru = Locale.getDefault().getLanguage().matches("ru|uk|be|kk");
        if (fresh.size() > 4) {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < Math.min(5, fresh.size()); i++) names.append(i > 0 ? ", " : "").append(fresh.get(i).getString("a"));
            show(ctx, nm, 1000, null, ru ? fresh.size() + " новых концертов" : fresh.size() + " new concerts", names.toString(), quiet);
            return;
        }
        for (JSONObject e : fresh) {
            String title = e.getString("a") + (ru ? " — " : " — ") + e.optString("c");
            String text = e.optString("v") + " · " + humanDate(e.optString("dl"), ru);
            show(ctx, nm, e.getString("id").hashCode(), e.getString("id"), title, text, quiet);
        }
    }

    /** За день до концерта, на который идёшь: «Разогрейся» с сетлистом. */
    static void warmUp(Context ctx, SharedPreferences p) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return;
            JSONArray going = arr(p.getString("goingEv", "[]"));
            JSONObject warmed = obj(p.getString("warmed", "{}"));
            long now = System.currentTimeMillis();
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
            boolean ru = Locale.getDefault().getLanguage().matches("ru|uk|be|kk");
            int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            if (h < 10 || h >= 22) return; // не будим
            ensureChannel(ctx);
            for (int i = 0; i < going.length(); i++) {
                JSONObject e = going.optJSONObject(i);
                if (e == null || warmed.has(e.optString("id"))) continue;
                long t;
                try { t = f.parse(e.optString("d")).getTime(); } catch (Exception ex) { continue; }
                long left = t - now;
                if (left < 4 * 3600000L || left > 36 * 3600000L) continue;
                warmed.put(e.optString("id"), now);
                String title = (ru ? "Скоро: " : "Soon: ") + e.optString("a");
                String text = e.optString("v") + (ru ? ". Разогрейся: что играли на последних концертах" : ". Warm up with the latest setlist");
                show(ctx, NotificationManagerCompat.from(ctx), ("warm" + e.optString("id")).hashCode(), "sl:" + e.optString("id"), title, text, false);
            }
            p.edit().putString("warmed", warmed.toString()).apply();
        } catch (Exception ignored) { }
    }

    private static void notifyDisco(Context ctx, SharedPreferences p, JSONArray disco) throws JSONException {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            return;
        ensureChannel(ctx);
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < Math.min(3, disco.length()); i++) names.append(i > 0 ? ", " : "").append(disco.getJSONObject(i).getString("a"));
        boolean ru = Locale.getDefault().getLanguage().matches("ru|uk|be|kk");
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        boolean quiet = p.getBoolean("quiet", true) && (h >= 23 || h < 9);
        show(ctx, NotificationManagerCompat.from(ctx), 1001, "disco",
                ru ? "Открытия недели" : "Discoveries of the week",
                (ru ? "Небольшие концерты в твоём вкусе: " : "Small gigs you may like: ") + names, quiet);
    }

    @SuppressWarnings("MissingPermission")
    private static void show(Context ctx, NotificationManagerCompat nm, int id, String eventId, String title, String text, boolean quiet) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (eventId != null) i.putExtra("soon_event", eventId);
        PendingIntent pi = PendingIntent.getActivity(ctx, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_soon)
                .setColor(0xFFFF5A36)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setSilent(quiet)
                .setContentIntent(pi);
        try { nm.notify(id, b.build()); } catch (SecurityException ignored) { }
    }

    static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager m = ctx.getSystemService(NotificationManager.class);
        if (m.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, ctx.getString(R.string.channel_announce), NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(ctx.getString(R.string.channel_announce_desc));
        m.createNotificationChannel(ch);
    }

    private static String humanDate(String iso, boolean ru) {
        try {
            String[] p = iso.split("-");
            int m = Integer.parseInt(p[1]);
            String[] ruM = {"января","февраля","марта","апреля","мая","июня","июля","августа","сентября","октября","ноября","декабря"};
            String[] enM = {"Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec"};
            return Integer.parseInt(p[2]) + " " + (ru ? ruM[m - 1] : enM[m - 1]) + " " + p[0];
        } catch (Exception e) { return iso; }
    }

    // ---------- сеть

    static JSONObject get(String url) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            // Ticketmaster: не больше 5 запросов в секунду
            long wait = 230 - (System.currentTimeMillis() - lastCall);
            if (wait > 0) Thread.sleep(wait);
            lastCall = System.currentTimeMillis();
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "SoonConcerts/1.1 (Android; personal concert alerts)");
            c.setRequestProperty("Accept", "application/json");
            int code = c.getResponseCode();
            if (code == 429) { c.disconnect(); Thread.sleep(1500L * (attempt + 1)); continue; }
            BufferedReader r = new BufferedReader(new InputStreamReader(code >= 400 ? c.getErrorStream() : c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            c.disconnect();
            if (code == 401) throw new Exception(url.contains("ticketmaster") ? "Ticketmaster не принял ключ" : url.contains("audioscrobbler") ? "Last.fm не принял ключ (с декабря 2026 нужен Pro)" : "HTTP 401");
            if (code >= 400 && !url.contains("audioscrobbler")) throw new Exception("HTTP " + code);
            return sb.length() == 0 ? new JSONObject() : new JSONObject(sb.toString());
        }
        throw new Exception("Слишком много запросов, попробуем позже");
    }

    static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    /** Ключ для сравнения имён: без регистра, диакритики и «the». */
    static String key(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        n = n.toLowerCase(Locale.ROOT).replace("&", "and").replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
        if (n.startsWith("the ")) n = n.substring(4);
        return n;
    }

    private static void progress(SharedPreferences p, String s) {
        p.edit().putString("progress", s).apply();
    }

    static JSONArray arr(String s) {
        try { return new JSONArray(s); } catch (Exception e) { return new JSONArray(); }
    }

    static JSONObject obj(String s) {
        try { return new JSONObject(s); } catch (Exception e) { return new JSONObject(); }
    }
}
