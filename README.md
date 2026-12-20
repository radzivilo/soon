# Soon. / Скоро.

Концерты артистов, которых ты слушаешь, рядом с тобой. Android-приложение на Capacitor 7, тот же подход, что у «Потрачено.».

## Как работает
- **Вкус:** Last.fm (`user.getTopArtists`). YouTube Music и Spotify попадают в Last.fm через [Pano Scrobbler](https://kawaiidango.github.io/pano-scrobbler/). Плюс ручной список (список с жанрами и поиск).
- **Афиша:** Ticketmaster Discovery API: артист ищется по точному имени (`attractions`), затем его концерты в радиусе от города (`events`, `latlong` + `radius`).
- **Похожие:** Last.fm `artist.getSimilar` → «Тебе может понравиться».
- **Фон:** WorkManager раз в 6 часов (`SyncWorker`) → новые концерты → уведомление.
- Сервера нет, ключи хранятся на телефоне.

## Код
- `src/app.html` — весь интерфейс; он же кликабельный прототип в браузере (`NATIVE=false`, демо-данные).
- `tools/build_www.py` — собирает `www/index.html` (локальные шрифты, `capacitor.js`).
- `android/app/src/main/java/app/soon/concerts/`
  - `Engine.java` — Last.fm, Ticketmaster, сравнение и уведомления;
  - `SoonPlugin.java` — мост к интерфейсу (`getState`, `setSettings`, `syncNow`, `requestNotifications`, `addToCalendar`);
  - `SyncWorker.java` — фоновая проверка;
  - `MainActivity.java` — открытие концерта из уведомления, пересоздание при раскрытии Flip.

## Сборка
Push в `main` → GitHub Actions собирает APK и кладёт его в Releases.
