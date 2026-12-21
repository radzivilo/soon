package app.soon.concerts;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Вкус без Last.fm (с декабря 2026 его API только для Pro):
 * твои артисты — ListenBrainz, похожие и популярность — Deezer, жанры — MusicBrainz.
 * Всё бесплатно и без ключей.
 */
final class Taste {
    private Taste() { }

    private static final String LB = "https://api.listenbrainz.org/1/";
    private static final Set<String> JUNK = new HashSet<>(java.util.Arrays.asList(
            "seen live", "favorites", "favourite", "favorite", "love", "awesome", "beautiful", "male vocalists",
            "female vocalists", "british", "american", "usa", "uk", "spanish", "00s", "10s", "2010s", "2020s", "90s", "80s", "all"));
    private static long mbLast = 0;

    /** Топ артистов пользователя ListenBrainz. Если статистика ещё не посчитана — по последним прослушиваниям. */
    static void topArtists(Map<String, JSONObject> artists, String user) throws Exception {
        int added = 0;
        for (String[] r : new String[][] { { "year", "100" }, { "all_time", "60" } }) {
            JSONObject j;
            try {
                j = Engine.get(LB + "stats/user/" + Engine.enc(user) + "/artists?range=" + r[0] + "&count=" + r[1]);
            } catch (Exception e) {
                if (String.valueOf(e.getMessage()).contains("404")) throw new Exception("ListenBrainz: нет пользователя «" + user + "»");
                throw e;
            }
            JSONObject pl = j.optJSONObject("payload");
            JSONArray a = pl != null ? pl.optJSONArray("artists") : null;
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject x = a.getJSONObject(i);
                if (put(artists, x.optString("artist_name"), x.optInt("listen_count"), "year".equals(r[0]))) added++;
            }
        }
        if (added > 0) return;
        // новый аккаунт: статистика считается раз в сутки, поэтому берём последние прослушивания
        JSONObject j = Engine.get(LB + "user/" + Engine.enc(user) + "/listens?count=1000");
        JSONObject pl = j.optJSONObject("payload");
        JSONArray l = pl != null ? pl.optJSONArray("listens") : null;
        Map<String, Integer> cnt = new HashMap<>();
        Map<String, String> names = new HashMap<>();
        for (int i = 0; l != null && i < l.length(); i++) {
            JSONObject tm = l.getJSONObject(i).optJSONObject("track_metadata");
            if (tm == null) continue;
            String n = tm.optString("artist_name");
            // «A feat. B», «A, B» → основной артист
            n = n.split("(?i)\\s+(feat\\.?|ft\\.?|featuring|&|x)\\s+|,\\s*")[0].trim();
            if (n.isEmpty()) continue;
            String k = Engine.key(n);
            cnt.put(k, cnt.getOrDefault(k, 0) + 1);
            names.putIfAbsent(k, n);
        }
        for (Map.Entry<String, Integer> e : cnt.entrySet()) put(artists, names.get(e.getKey()), e.getValue(), true);
    }

    private static boolean put(Map<String, JSONObject> artists, String n, int plays, boolean main) throws Exception {
        if (n == null || n.isEmpty()) return false;
        String k = Engine.key(n);
        JSONObject cur = artists.get(k);
        if (cur == null) {
            artists.put(k, new JSONObject().put("n", n).put("plays", plays).put("src", "lb"));
            return true;
        }
        if (main || cur.optInt("plays") == 0) {
            cur.put("plays", Math.max(cur.optInt("plays"), plays));
            if ("manual".equals(cur.optString("src"))) cur.put("src", "manual+lb");
        }
        return false;
    }

    /** Артист в Deezer (кэш dz): id, фото, фанаты. null — не нашли. */
    static JSONObject deezer(JSONObject dz, String name, long now) {
        String key = Engine.key(name);
        JSONObject d = dz.optJSONObject(key);
        if (d != null && now - d.optLong("ts") < 14L * 86400000L && d.has("looked")) return d.has("dzid") ? d : null;
        d = d == null ? new JSONObject() : d;
        try {
            d.put("ts", now).put("looked", 1);
            JSONObject r = Engine.get("https://api.deezer.com/search/artist?limit=5&q=" + Engine.enc(name));
            JSONArray da = r.optJSONArray("data");
            JSONObject hit = null;
            for (int j = 0; da != null && j < da.length(); j++)
                if (Engine.key(da.getJSONObject(j).optString("name")).equals(key)) { hit = da.getJSONObject(j); break; }
            if (hit != null) d.put("pic", hit.optString("picture_xl", hit.optString("picture_medium"))).put("fans", hit.optInt("nb_fan")).put("dzid", hit.optLong("id"));
            dz.put(key, d);
        } catch (Exception e) {
            return null;
        }
        return d.has("dzid") ? d : null;
    }

    /** Похожие артисты из Deezer: [{name, match 0..1}]. */
    static JSONArray similar(JSONObject dz, String name, int limit, long now) {
        JSONArray out = new JSONArray();
        JSONObject d = deezer(dz, name, now);
        if (d == null) return out;
        try {
            JSONObject r = Engine.get("https://api.deezer.com/artist/" + d.optLong("dzid") + "/related?limit=" + limit);
            JSONArray a = r.optJSONArray("data");
            int n = a == null ? 0 : a.length();
            for (int i = 0; i < n; i++) {
                JSONObject x = a.getJSONObject(i);
                out.put(new JSONObject().put("name", x.optString("name")).put("match", 1.0 - (double) i / (n + 5)));
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Популярность (фанаты Deezer) и жанры (теги MusicBrainz), с кэшем на 30 дней. allowNew=false — только из кэша. */
    static JSONObject info(JSONObject cache, JSONObject dz, String name, long now, boolean allowNew) {
        String key = Engine.key(name);
        JSONObject c = cache.optJSONObject(key);
        if (c != null && now - c.optLong("ts") < 30L * 86400000L) return c;
        if (!allowNew) return null;
        try {
            JSONObject o = new JSONObject().put("ts", now);
            JSONObject d = deezer(dz, name, now);
            o.put("listeners", d != null ? d.optInt("fans") : 0);
            JSONArray tags = new JSONArray();
            long wait = 1100 - (System.currentTimeMillis() - mbLast); // MusicBrainz: 1 запрос в секунду
            if (wait > 0) Thread.sleep(wait);
            mbLast = System.currentTimeMillis();
            JSONObject r = Engine.get("https://musicbrainz.org/ws/2/artist/?fmt=json&limit=3&query=" + Engine.enc("artist:\"" + name.replace("\"", "") + "\""));
            JSONArray as = r.optJSONArray("artists");
            for (int i = 0; as != null && i < as.length(); i++) {
                JSONObject a = as.getJSONObject(i);
                if (a.optInt("score") < 90 || !Engine.key(a.optString("name")).equals(key)) continue;
                JSONArray tl = a.optJSONArray("tags");
                java.util.List<JSONObject> list = new java.util.ArrayList<>();
                for (int t = 0; tl != null && t < tl.length(); t++) list.add(tl.getJSONObject(t));
                java.util.Collections.sort(list, (x, y) -> y.optInt("count") - x.optInt("count"));
                for (JSONObject t : list) {
                    String s = t.optString("name").toLowerCase().trim();
                    if (!s.isEmpty() && !JUNK.contains(s) && tags.length() < 8) tags.put(s);
                }
                break;
            }
            o.put("tags", tags);
            cache.put(key, o);
            return o;
        } catch (Exception e) {
            return null;
        }
    }
}
