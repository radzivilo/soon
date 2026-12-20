package app.soon.concerts;

import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Нишевые концерты.
 *  1. Вся афиша города с Songkick (страницы metro-area, в них JSON-LD MusicEvent) — сюда попадают
 *     маленькие залы, которых нет в Ticketmaster (Sala El Sol, Siroco, Wurlitzer, Villanos…).
 *  2. Концерты моих артистов, которых нет в Ticketmaster, добавляются в основную афишу.
 *  3. Любимые залы: вся их афиша + уведомление о новых концертах.
 *  4. «Открытия»: незнакомые артисты из афиши, похожие по звучанию (граф похожих Last.fm + теги),
 *     с числом слушателей (ползунок «размер») и 30-секундным отрывком из Deezer.
 */
public class Disco {

    static final String UA = "Mozilla/5.0 (Linux; Android 14; SM-F766B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";
    private static final Pattern LD = Pattern.compile("<script[^>]*application/ld\\+json[^>]*>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern SKID = Pattern.compile("/(?:concerts|id)/(\\d+)");
    private static final Pattern LOCAL = Pattern.compile("spanish|spain|espa[nñ]ol|madrid|barcelona|catal|valencia|andalu|galleg|vasco|euskal|sevilla|bilbao|portugu|lisboa|indie espa");
    private static final Set<String> JUNK = new HashSet<>(java.util.Arrays.asList(
            "seen live", "favorites", "favourite", "favorite", "love", "awesome", "beautiful", "male vocalists",
            "female vocalists", "british", "american", "usa", "uk", "00s", "10s", "2010s", "2020s", "90s", "80s", "all", "albums i own", "under 2000 listeners"));
    private static long lastCall = 0;

    static class Result {
        List<JSONObject> mine = new ArrayList<>();       // концерты моих артистов, найденные только на Songkick
        List<JSONObject> venueEvents = new ArrayList<>(); // афиша любимых залов
        JSONArray venues = new JSONArray();
        JSONArray disco = new JSONArray();
    }

    static Result run(SharedPreferences p, Map<String, JSONObject> artists, String lfKey, Set<String> tmDays) throws Exception {
        Result res = new Result();
        String metro = p.contains("metro") ? p.getString("metro", "") : metroFor(p.getString("city", "Мадрид"));
        if (metro.isEmpty()) return res;
        long now = System.currentTimeMillis();

        // ---------- 1. афиша города
        List<JSONObject> sk = fetchMetro(p, metro, now, now + 150L * 86400000L, 20);

        // ---------- 2. залы
        Map<String, JSONObject> venues = new LinkedHashMap<>();
        for (JSONObject e : sk) {
            String v = e.optString("v");
            if (v.isEmpty()) continue;
            JSONObject x = venues.get(v);
            if (x == null) { x = new JSONObject().put("n", v).put("lat", e.optString("lat")).put("lon", e.optString("lon")).put("cnt", 0); venues.put(v, x); }
            x.put("cnt", x.getInt("cnt") + 1);
        }
        List<JSONObject> vl = new ArrayList<>(venues.values());
        Collections.sort(vl, (a, b) -> b.optInt("cnt") - a.optInt("cnt"));
        for (int i = 0; i < Math.min(120, vl.size()); i++) res.venues.put(vl.get(i));
        Set<String> follow = new HashSet<>();
        JSONArray vf = Engine.arr(p.getString("venuesF", "[]"));
        for (int i = 0; i < vf.length(); i++) follow.add(vf.optString(i));

        // ---------- 3. мои артисты и любимые залы
        Set<String> nope = new HashSet<>();
        JSONArray np = Engine.arr(p.getString("nope", "[]"));
        for (int i = 0; i < np.length(); i++) nope.add(Engine.key(np.optString(i)));
        List<JSONObject> candidates = new ArrayList<>();
        for (JSONObject e : sk) {
            JSONArray perf = e.getJSONArray("perf");
            String mine = null;
            for (int i = 0; i < perf.length(); i++) {
                JSONObject a = artists.get(Engine.key(perf.getString(i)));
                if (a != null) { mine = a.getString("n"); break; }
            }
            if (mine != null) {
                if (!tmDays.contains(Engine.key(mine) + "|" + e.getString("dl"))) {
                    JSONObject c = new JSONObject(e.toString()).put("a", mine);
                    res.mine.add(c);
                }
                continue;
            }
            if (follow.contains(e.optString("v"))) res.venueEvents.add(new JSONObject(e.toString()).put("vf", 1));
            if (perf.length() > 0 && !nope.contains(Engine.key(perf.getString(0)))) candidates.add(e);
        }

        // ---------- 4. вкус: похожие артисты и теги
        if (lfKey.isEmpty() || artists.isEmpty()) return res;
        JSONObject info = Engine.obj(p.getString("lfinfo", "{}"));
        JSONObject sim = Engine.obj(p.getString("sim", "{}"));
        if (now - p.getLong("simTs", 0) > 3L * 86400000L || sim.length() == 0) {
            sim = new JSONObject();
            int k = 0;
            for (JSONObject a : artists.values()) {
                if (k++ >= 25) break;
                progress(p, "Учим твой вкус: " + k + " из 25");
                double w = 1.0 - k / 40.0;
                try {
                    JSONObject r = Engine.get("https://ws.audioscrobbler.com/2.0/?method=artist.getsimilar&limit=50&autocorrect=1&format=json&api_key=" + Engine.enc(lfKey) + "&artist=" + Engine.enc(a.getString("n")));
                    JSONArray sa = r.optJSONObject("similarartists") != null ? r.getJSONObject("similarartists").optJSONArray("artist") : null;
                    if (sa == null) continue;
                    for (int j = 0; j < sa.length(); j++) {
                        JSONObject s = sa.getJSONObject(j);
                        String sk2 = Engine.key(s.optString("name"));
                        double v = s.optDouble("match", 0) * w;
                        JSONObject cur = sim.optJSONObject(sk2);
                        if (cur == null) sim.put(sk2, new JSONObject().put("s", v).put("by", a.getString("n")));
                        else { if (v > cur.optDouble("best", 0)) cur.put("by", a.getString("n")).put("best", v); cur.put("s", cur.optDouble("s") + v); }
                    }
                } catch (Exception ignored) { }
            }
            p.edit().putString("sim", sim.toString()).putLong("simTs", now).apply();
        }
        // профиль тегов по топ-30 артистам
        Map<String, Double> prof = new HashMap<>();
        int k = 0, lookups = 0;
        for (JSONObject a : artists.values()) {
            if (k++ >= 30) break;
            JSONObject in = lfInfo(info, a.getString("n"), lfKey, now);
            if (in == null) continue;
            JSONArray t = in.optJSONArray("tags");
            double w = 1.0 - k / 45.0;
            for (int i = 0; t != null && i < t.length(); i++) {
                String tag = t.getString(i);
                prof.put(tag, prof.getOrDefault(tag, 0.0) + w * (1.0 - i * 0.12));
            }
        }
        double pmax = 0.001;
        for (double v : prof.values()) pmax = Math.max(pmax, v);
        double smax = 0.001;
        for (Iterator<String> it = sim.keys(); it.hasNext(); ) smax = Math.max(smax, sim.getJSONObject(it.next()).optDouble("s"));

        // ---------- 5. оцениваем кандидатов (ближайшие сначала)
        Map<String, JSONObject> best = new LinkedHashMap<>();
        for (JSONObject e : candidates) {
            String name = e.getJSONArray("perf").getString(0);
            String key = Engine.key(name);
            JSONObject s = sim.optJSONObject(key);
            JSONObject in = info.optJSONObject(key);
            if (in == null && lookups < 140) {
                lookups++;
                progress(p, "Слушаем незнакомых артистов: " + lookups);
                in = lfInfo(info, name, lfKey, now);
            }
            double simScore = s != null ? Math.min(1.0, s.optDouble("s") / smax * 1.6) : 0;
            double tagScore = 0;
            List<String> tags = new ArrayList<>();
            int listeners = -1;
            if (in != null) {
                listeners = in.optInt("listeners", -1);
                JSONArray t = in.optJSONArray("tags");
                for (int i = 0; t != null && i < t.length(); i++) {
                    String tag = t.getString(i);
                    tags.add(tag);
                    tagScore += prof.getOrDefault(tag, 0.0) / pmax * (1.0 - i * 0.12);
                }
                tagScore = Math.min(1.0, tagScore / 2.2);
            }
            double score = 0.6 * simScore + 0.4 * tagScore;
            if (score < 0.12) continue;
            JSONObject prev = best.get(key);
            if (prev != null) continue; // один (ближайший) концерт на артиста
            JSONObject o = new JSONObject(e.toString());
            o.put("a", name).put("score", Math.round(score * 100) / 100.0).put("listeners", listeners);
            JSONArray tg = new JSONArray();
            for (int i = 0; i < Math.min(4, tags.size()); i++) tg.put(tags.get(i));
            o.put("tags", tg);
            String joined = String.join(" ", tags);
            o.put("local", LOCAL.matcher(joined).find());
            if (s != null && simScore >= tagScore) o.put("why", "похоже на " + s.optString("by"));
            else if (!tags.isEmpty()) o.put("why", "теги: " + String.join(", ", tags.subList(0, Math.min(3, tags.size()))));
            best.put(key, o);
        }
        List<JSONObject> ranked = new ArrayList<>(best.values());
        Collections.sort(ranked, (a, b) -> Double.compare(b.optDouble("score"), a.optDouble("score")));

        // ---------- 6. отрывки Deezer для лучших
        JSONObject dz = Engine.obj(p.getString("dz", "{}"));
        for (int i = 0; i < Math.min(45, ranked.size()); i++) {
            JSONObject o = ranked.get(i);
            String key = Engine.key(o.getString("a"));
            JSONObject d = dz.optJSONObject(key);
            if (d == null || now - d.optLong("ts") > 14L * 86400000L) {
                progress(p, "Готовим отрывки: " + (i + 1));
                d = new JSONObject().put("ts", now);
                try {
                    JSONObject r = Engine.get("https://api.deezer.com/search/artist?limit=5&q=" + Engine.enc(o.getString("a")));
                    JSONArray da = r.optJSONArray("data");
                    JSONObject hit = null;
                    for (int j = 0; da != null && j < da.length(); j++)
                        if (Engine.key(da.getJSONObject(j).optString("name")).equals(key)) { hit = da.getJSONObject(j); break; }
                    if (hit != null) {
                        d.put("pic", hit.optString("picture_xl", hit.optString("picture_medium"))).put("fans", hit.optInt("nb_fan")).put("dzid", hit.optLong("id"));
                        JSONObject top = Engine.get("https://api.deezer.com/artist/" + hit.optLong("id") + "/top?limit=1");
                        JSONArray ta = top.optJSONArray("data");
                        if (ta != null && ta.length() > 0) d.put("preview", ta.getJSONObject(0).optString("preview")).put("track", ta.getJSONObject(0).optString("title"));
                    }
                } catch (Exception ignored) { }
                dz.put(key, d);
            }
            for (String f : new String[] { "pic", "fans", "preview", "track", "dzid" }) if (d.has(f)) o.put(f, d.get(f));
        }
        for (int i = 0; i < Math.min(80, ranked.size()); i++) res.disco.put(ranked.get(i));

        // чистим кэши
        p.edit().putString("lfinfo", trim(info, now, 45).toString()).putString("dz", trim(dz, now, 30).toString()).apply();
        return res;
    }

    /** Афиша Songkick по городу в интервале дат. */
    static List<JSONObject> fetchMetro(SharedPreferences p, String metro, long from, long to, int maxPages) throws Exception {
        List<JSONObject> sk = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int page = 1; page <= maxPages; page++) {
            if (p != null) progress(p, "Афиша маленьких залов: страница " + page);
            String html;
            try { html = text("https://www.songkick.com/metro-areas/" + metro + "?page=" + page); } catch (Exception e) { if (page == 1) throw e; break; }
            int found = 0;
            boolean past = false;
            Matcher m = LD.matcher(html);
            while (m.find()) {
                Object j;
                try { j = new org.json.JSONTokener(m.group(1).trim()).nextValue(); } catch (Exception e) { continue; }
                JSONArray list = j instanceof JSONArray ? (JSONArray) j : new JSONArray().put(j);
                for (int i = 0; i < list.length(); i++) {
                    JSONObject e = list.optJSONObject(i);
                    if (e == null || !e.optString("@type").contains("Event")) continue;
                    JSONObject o = parse(e);
                    if (o == null || !seen.add(o.getString("id"))) continue;
                    found++;
                    long ts = o.optLong("ts");
                    if (ts > to) { past = true; continue; }
                    if (ts < from - 86400000L) continue;
                    sk.add(o);
                }
            }
            if (found == 0 || past) break;
        }
        return sk;
    }

    static String metroFor(String city) {
        switch (city) {
            case "Барселона": return "28714-spain-barcelona";
            case "Валенсия": return "28802-spain-valencia";
            case "Севилья": return "34871-spain-seville";
            case "Бильбао": return "28716-spain-bilbao";
            case "Малага": return "71431-spain-malaga";
            case "Сарагоса": return "28809-spain-zaragoza";
            case "Аликанте": return "34604-spain-alicante";
            case "Лиссабон": return "31802-portugal-lisbon";
            case "Порту": return "31805-portugal-porto";
            case "Пальма": return "";
            default: return "28755-spain-madrid";
        }
    }

    private static JSONObject trim(JSONObject cache, long now, int days) {
        JSONObject out = new JSONObject();
        try {
            for (Iterator<String> it = cache.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject v = cache.optJSONObject(k);
                if (v != null && now - v.optLong("ts") < days * 86400000L) out.put(k, v);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Слушатели и теги артиста из Last.fm (с кэшем). */
    private static JSONObject lfInfo(JSONObject cache, String name, String lfKey, long now) {
        String key = Engine.key(name);
        JSONObject c = cache.optJSONObject(key);
        if (c != null && now - c.optLong("ts") < 30L * 86400000L) return c;
        try {
            JSONObject r = Engine.get("https://ws.audioscrobbler.com/2.0/?method=artist.getinfo&autocorrect=1&format=json&api_key=" + Engine.enc(lfKey) + "&artist=" + Engine.enc(name));
            JSONObject a = r.optJSONObject("artist");
            JSONObject o = new JSONObject().put("ts", now);
            if (a != null) {
                JSONObject stats = a.optJSONObject("stats");
                o.put("listeners", stats != null ? stats.optInt("listeners") : 0);
                JSONArray tags = new JSONArray();
                JSONObject tg = a.optJSONObject("tags");
                JSONArray tl = tg != null ? tg.optJSONArray("tag") : null;
                for (int i = 0; tl != null && i < tl.length(); i++) {
                    String t = tl.getJSONObject(i).optString("name").toLowerCase().trim();
                    if (!t.isEmpty() && !JUNK.contains(t)) tags.put(t);
                }
                o.put("tags", tags);
            } else o.put("listeners", 0).put("tags", new JSONArray());
            cache.put(key, o);
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /** MusicEvent из JSON-LD Songkick → наш формат. */
    private static JSONObject parse(JSONObject e) {
        try {
            if (e.optString("eventStatus").contains("Cancelled")) return null;
            String url = e.optString("url");
            Matcher m = SKID.matcher(url);
            String id = m.find() ? m.group(1) : String.valueOf(url.hashCode());
            String start = e.optString("startDate");
            if (start.length() < 10) return null;
            String date = start.substring(0, 10);
            String time = start.length() >= 16 ? start.substring(11, 16) : "";
            long ts = java.sql.Date.valueOf(date).getTime();
            if (ts < System.currentTimeMillis() - 86400000L) return null;
            JSONObject o = new JSONObject();
            o.put("id", "sk" + id).put("src", "sk").put("ts", ts);
            o.put("title", e.optString("name"));
            o.put("d", date + "T" + (time.isEmpty() || "00:00".equals(time) ? "20:00" : time));
            o.put("noTime", time.isEmpty() || "00:00".equals(time));
            o.put("dl", date);
            o.put("url", url.replaceAll("\\?utm.*$", ""));
            o.put("fest", url.contains("/festivals/"));
            JSONObject loc = e.optJSONObject("location");
            if (loc != null) {
                o.put("v", loc.optString("name"));
                JSONObject ad = loc.optJSONObject("address");
                o.put("c", ad != null ? ad.optString("addressLocality") : "");
                o.put("addr", ad != null ? ad.optString("streetAddress") : "");
                JSONObject geo = loc.optJSONObject("geo");
                if (geo != null) o.put("lat", String.valueOf(geo.optDouble("latitude"))).put("lon", String.valueOf(geo.optDouble("longitude")));
            }
            JSONArray perf = new JSONArray();
            String genre = "";
            JSONArray pa = e.optJSONArray("performer");
            for (int i = 0; pa != null && i < pa.length(); i++) {
                JSONObject x = pa.optJSONObject(i);
                if (x == null) continue;
                perf.put(x.optString("name"));
                if (genre.isEmpty() && x.optJSONArray("genre") != null && x.getJSONArray("genre").length() > 0) genre = x.getJSONArray("genre").optString(0);
            }
            if (perf.length() == 0) return null;
            o.put("perf", perf).put("genre", genre);
            return o;
        } catch (Exception ex) {
            return null;
        }
    }

    static String text(String url) throws Exception {
        long wait = 450 - (System.currentTimeMillis() - lastCall);
        if (wait > 0) Thread.sleep(wait);
        lastCall = System.currentTimeMillis();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml");
        c.setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8");
        int code = c.getResponseCode();
        if (code >= 400) { c.disconnect(); throw new Exception("Songkick: HTTP " + code); }
        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        r.close();
        c.disconnect();
        return sb.toString();
    }

    private static void progress(SharedPreferences p, String s) {
        p.edit().putString("progress", s).apply();
    }
}
