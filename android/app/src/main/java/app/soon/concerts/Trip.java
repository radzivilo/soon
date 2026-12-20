package app.soon.concerts;

import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Режим поездки: вся музыкальная афиша другого города на даты поездки
 * (Ticketmaster по координатам + Songkick по городу), разложенная на
 * «твои артисты», «похожие на твоих» и «остальное».
 */
public class Trip {

    static JSONObject search(SharedPreferences p, double lat, double lon, String from, String to, String metro) throws Exception {
        String tmKey = p.getString("tmKey", "").trim();
        long fromTs = java.sql.Date.valueOf(from).getTime();
        long toTs = java.sql.Date.valueOf(to).getTime() + 86400000L;

        Map<String, String> mine = new HashMap<>();
        JSONArray arts = Engine.arr(p.getString("artists", "[]"));
        for (int i = 0; i < arts.length(); i++) {
            String n = arts.getJSONObject(i).optString("n");
            mine.put(Engine.key(n), n);
        }
        JSONObject sim = Engine.obj(p.getString("sim", "{}"));
        Set<String> nope = new HashSet<>();
        JSONArray np = Engine.arr(p.getString("nope", "[]"));
        for (int i = 0; i < np.length(); i++) nope.add(Engine.key(np.optString(i)));

        List<JSONObject> all = new ArrayList<>();
        Set<String> dayKeys = new HashSet<>();
        String err = "";

        // Ticketmaster: вся музыка в радиусе 40 км на эти даты
        if (!tmKey.isEmpty()) {
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            iso.setTimeZone(TimeZone.getTimeZone("UTC"));
            try {
                for (int page = 0; page < 3; page++) {
                    JSONObject r = Engine.get("https://app.ticketmaster.com/discovery/v2/events.json?classificationName=music&size=200&sort=date,asc&unit=km&radius=40&locale=*"
                            + "&latlong=" + lat + "," + lon + "&startDateTime=" + iso.format(new Date(fromTs)) + "&endDateTime=" + iso.format(new Date(toTs))
                            + "&page=" + page + "&apikey=" + Engine.enc(tmKey));
                    JSONObject emb = r.optJSONObject("_embedded");
                    JSONArray ev = emb == null ? null : emb.optJSONArray("events");
                    if (ev == null) break;
                    for (int i = 0; i < ev.length(); i++) {
                        JSONObject o = tm(ev.getJSONObject(i));
                        if (o != null && dayKeys.add(Engine.key(o.getString("a")) + "|" + o.getString("dl"))) all.add(o);
                    }
                    JSONObject pg = r.optJSONObject("page");
                    if (pg == null || pg.optInt("number") + 1 >= pg.optInt("totalPages")) break;
                }
            } catch (Exception e) { err = String.valueOf(e.getMessage()); }
        }
        // Songkick: маленькие залы
        if (metro != null && !metro.isEmpty()) {
            try {
                for (JSONObject o : Disco.fetchMetro(null, metro, fromTs, toTs, 8)) {
                    String a = o.getJSONArray("perf").getString(0);
                    o.put("a", a);
                    if (dayKeys.add(Engine.key(a) + "|" + o.getString("dl"))) all.add(o);
                }
            } catch (Exception e) { if (err.isEmpty()) err = String.valueOf(e.getMessage()); }
        }

        JSONArray outMine = new JSONArray(), outSim = new JSONArray(), outOther = new JSONArray();
        for (JSONObject o : all) {
            String a = o.optString("a");
            String k = Engine.key(a);
            // в Songkick у концерта бывает несколько артистов: ищем своих среди всех
            String hit = mine.get(k);
            JSONArray perf = o.optJSONArray("perf");
            for (int i = 0; hit == null && perf != null && i < perf.length(); i++) hit = mine.get(Engine.key(perf.optString(i)));
            if (hit != null) { outMine.put(o.put("a", hit)); continue; }
            if (nope.contains(k)) continue;
            JSONObject s = sim.optJSONObject(k);
            if (s != null) { outSim.put(o.put("why", "похоже на " + s.optString("by")).put("score", s.optDouble("s"))); continue; }
            if (outOther.length() < 120) outOther.put(o);
        }
        return new JSONObject().put("mine", outMine).put("similar", outSim).put("other", outOther).put("error", err);
    }

    private static JSONObject tm(JSONObject e) {
        try {
            JSONObject dates = e.optJSONObject("dates");
            if (dates == null) return null;
            JSONObject st = dates.optJSONObject("status");
            if (st != null && "cancelled".equals(st.optString("code"))) return null;
            JSONObject start = dates.optJSONObject("start");
            if (start == null || start.optString("localDate").isEmpty()) return null;
            String date = start.getString("localDate"), time = start.optString("localTime", "");
            JSONObject emb = e.optJSONObject("_embedded");
            String artist = e.optString("name");
            if (emb != null && emb.optJSONArray("attractions") != null && emb.getJSONArray("attractions").length() > 0)
                artist = emb.getJSONArray("attractions").getJSONObject(0).optString("name", artist);
            JSONObject o = new JSONObject().put("id", e.getString("id")).put("a", artist).put("title", e.optString("name"))
                    .put("d", date + "T" + (time.length() >= 5 ? time.substring(0, 5) : "20:00")).put("noTime", time.isEmpty())
                    .put("dl", date).put("url", e.optString("url")).put("src", "tm");
            if (emb != null && emb.optJSONArray("venues") != null && emb.getJSONArray("venues").length() > 0) {
                JSONObject v = emb.getJSONArray("venues").getJSONObject(0);
                o.put("v", v.optString("name"));
                o.put("c", v.optJSONObject("city") != null ? v.getJSONObject("city").optString("name") : "");
                JSONObject loc = v.optJSONObject("location");
                if (loc != null) o.put("lat", loc.optString("latitude")).put("lon", loc.optString("longitude"));
            }
            JSONArray pr = e.optJSONArray("priceRanges");
            if (pr != null && pr.length() > 0 && pr.getJSONObject(0).has("min"))
                o.put("min", pr.getJSONObject(0).optDouble("min")).put("cur", pr.getJSONObject(0).optString("currency"));
            JSONArray cl = e.optJSONArray("classifications");
            if (cl != null && cl.length() > 0) {
                JSONObject c = cl.getJSONObject(0);
                String g = c.optJSONObject("genre") != null ? c.getJSONObject("genre").optString("name") : "";
                String sg = c.optJSONObject("subGenre") != null ? c.getJSONObject("subGenre").optString("name") : "";
                o.put("genre", g + "|" + sg);
            }
            return o;
        } catch (Exception ex) {
            return null;
        }
    }
}
