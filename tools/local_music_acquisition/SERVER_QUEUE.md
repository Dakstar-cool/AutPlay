# Server file queue

Очередь скачивает файлы отдельно от базы и Vault AutPlay. Лимит входа — 2 MiB и 10 000 строк,
поэтому плейлист из 4 591 трека не нужно делить на пакеты. Повторяющиеся artist/title/album
после нормализации пробелов и регистра объединяются. Версии и альбомы не объединяются нечётко.

## Общий лимит фоновых загрузок

Стандартные очереди одного Linux-хоста могут совместно ограничивать скорость получения
медиа. По умолчанию механизм выключен. Для подключения и проверки без обращения к
провайдерам см. [управление сетевой нагрузкой](NETWORK_BUDGET.md).

## Хранение после публикации в Vault

Для серверной очереди есть отдельный [режим передачи в Vault](../ACQUISITION_VAULT_BRIDGE.md#retiring-a-queue-copy-after-publication).
Его включает оператор. Загрузчику нужны `ACQUISITION_VAULT_INDEX` с абсолютным путём к
реестру публикаций и `ACQUISITION_VAULT_OWNER` с UUID владельца. Контейнер читает реестр
без права записи. Само хранилище и доступ к базе загрузчику не передаются.

Сначала проверяют отчёт, затем режим `--index-only`. Он регистрирует уже опубликованные
файлы без удаления. Для старых квитанций нужен дополнительный флаг `--include-existing`.
Очистка включается отдельно через `--apply`. С флагом `--watch` она повторяется после
освобождения блокировки очереди. Неподтверждённые записи остаются в папке загрузчика.

После передачи остаётся `stored.json`. Для новой очереди с тем же точным ключом достаточно
реестра владельца, даже в другой папке. Пока публикация не подтверждена, параллельным
загрузчикам нужен общий каталог вывода. При потере реестра, конфликте квитанций или
недоступности опубликованного варианта требуется проверка. Восстанавливайте реестр из
резервной копии вместе с квитанциями. Команда `verify` проверяет оставшиеся локальные
файлы по байтам, а переданные в Vault треки по реестру. Для очереди из контейнера на
хосте можно указать фактический каталог через `--output-dir`.

## Что гарантирует очередь

- Результат сохраняется после каждого трека. SIGINT/SIGTERM прекращает выдачу новых задач и
  даёт уже выполняющимся задачам завершиться. После жёсткого обрыва готовая квитанция
  восстанавливается без сетевого запроса; незавершённая попытка повторяется в пределах бюджета.
- Перед публикацией выполняется полное декодирование ffmpeg, сверяются размер, полный SHA-256
  и отпечаток, возвращённый провайдером. Каталог трека публикуется атомарным переименованием.
  На Linux локальная файловая система получает fsync файлов и родительских каталогов.
- Повторный запуск проверяет квитанции и метаданные завершённых файлов через локальный индекс.
  Изменение файла или истечение срока кеша требует полной проверки SHA-256. Повреждённый или
  удалённый файл получает `needs_review`; автоматической перезаписи и удаления нет.
- По умолчанию временные ошибки повторяются до 3 попыток, с интервалами 60 и 120 секунд.
  Источник после двух сбоев получает паузу, затем допускается пробный запрос. Если все источники
  отключились, оставшаяся очередь ждёт следующего запуска, не расходуя попытки на тысячи строк.
  Если параллельная задача дождалась уже отключённого источника, такой пропуск тоже не расходует
  бюджет. При сочетании отсутствия совпадений и отключённого источника трек остаётся в `retry`.
  Настоящая ошибка любого источника расходует попытку, даже если следующий источник отключён.
- `not_found`, `failed`, `retry` и `needs_review` считаются отдельно. Ненайденные треки повторяются
  только по явной команде. Отсутствие совпадения не означает успешную загрузку.
- Два процесса не могут одновременно работать с одной очередью или одним каталогом результатов.
  Параллельность — 1–4 строки. В стандартной очереди HTTP-загрузчик Hitmo обрабатывает
  до двух разных треков одновременно в отдельных сессиях. Флаг `--hitmo-concurrency 1`
  возвращает последовательную обработку. Общий лимит задаёт `--workers`.
  Для YouTube и SoundCloud второй запрос включают отдельно флагами
  `--yt-dlp-concurrency 2` и `--soundcloud-concurrency 2`.

Предполагаются приватные каталоги на обычной локальной файловой системе. Гарантии fsync/rename
не распространяются на NFS/SMB/FUSE. Windows проверяет восстановление после сбоя процесса,
но стандартный Python не обеспечивает здесь fsync каталогов при потере питания.

## Команды

Все прежние настройки источников работают и с очередью:

```sh
uv run --frozen local-music-acquire /input/playlist.txt \
  --output-dir /music --queue-dir /queue \
  --jamendo-client-id-file /run/secrets/jamendo-client-id \
  --hitmo-rights-confirmed --disable-yt-dlp \
  --workers 2 --normalize-numbered
```

Ту же команду можно повторять: существующий прогресс подхватывается автоматически. Флаги
`--queue-max-attempts` и `--queue-retry-seconds` задают бюджет повторов. В режиме очереди
fallback после ограниченной ошибки источника включён. Команда завершает один проход;
код `75` означает, что осталась работа для следующего запуска, `0` — всё скачано либо стоит пауза,
`1` — проход завершён с пропусками/ошибками, `2` — проблема конфигурации или файловой системы.

```sh
local-music-acquire queue status --queue-dir /queue
local-music-acquire queue pause --queue-dir /queue
local-music-acquire queue resume --queue-dir /queue
local-music-acquire queue retry --queue-dir /queue
local-music-acquire queue retry --queue-dir /queue --include-not-found
local-music-acquire queue verify --queue-dir /queue
```

`resume` снимает паузу; исполнитель запускается прежней командой или systemd. `retry` выдаёт
новый бюджет только ошибочным/ожидающим строкам; скачанные и `needs_review` не изменяются.
`--miss-cache-ttl-seconds 21600` позволяет шесть часов не повторять подтверждённые безрезультатные
поиски при следующей попытке того же трека. Ошибки не кэшируются. Кэш по умолчанию выключен;
`retry` очищает его для повторяемых строк. Изменение кода, каталогов или настроек источников
также отменяет записи. Подробности — в разделе производительности [README](README.md).
Для изменённого плейлиста нужен новый `--queue-dir`; тот же `--output-dir` позволяет использовать
ранее завершённые квитанции по совпадающему ключу трека.

Результаты: `/music/tracks/<ключ>/<источник>/<аудиофайл>` и приватная `receipt.json` с
artist/title/album, размером, полным SHA-256 и источником. Незавершённые/отклонённые байты остаются
в `/music/.acquire/`, отдельно от готовой музыки. Каталог `/music/tracks` можно импортировать
позже, отдельной операцией. Очередь не утверждает, что эти файлы уже находятся в AutPlay.

## Проверка зависимостей

Добавьте `--check-runtime` к команде очереди. Проверьте в JSON поле `runtime` для ffmpeg,
ffprobe, Node, файлов доступа и Xray, а также `queue_sources` и `source_order`.
Код выхода 0 возможен при отсутствии зависимости. Доступность сервисов по сети и права
на конкретные записи проверяются отдельно.

В Docker закреплён Node.js 22: [yt-dlp требует поддерживаемый JavaScript runtime](https://github.com/yt-dlp/yt-dlp/wiki/EJS).
В прежнем серверном окружении Node 20 не подходил. Шаблон службы пока сохраняет `--disable-yt-dlp`,
поскольку доступность YouTube с сервера не подтверждена. После успешной сетевой проверки можно
заменить его на `--yt-dlp-rights-confirmed`. Yandex включается прежними параметрами
`--yandex-token-file` и `--yandex-rights-confirmed`, с отдельным read-only mount файла токена.

## Серверная очередь 1.1.8

Чтобы заполнить недостающие длительности при создании обычной TXT-очереди,
установите `ACQUISITION_AUTO_DURATIONS=1` для `docker/run-queue.sh` или передайте
`--auto-durations` в CLI. Очередь передаёт пары «исполнитель и название» в iTunes Search API.
Записи с известным эталоном пропускаются. На 100 неизвестных пар потребуется от 5 минут.
В каталоге очереди сохраняются отдельные файлы `duration-lookup/<ключ>.json` со статусом,
длительностью и ссылкой на найденное издание. Сохраняйте их при переносе очереди.
Статус, проверка и продолжение готовой очереди не выполняют поиск в каталоге Apple.

Для одного резервного запроса SoundCloud за раз CLI заранее запускает изолированный
одноразовый процесс, который загружает библиотеки и ждёт ввода. Только после отказа
Hitmo он получает данные трека. Карточки с одними защищёнными потоками без указания
оригинала пропускаются до детального запроса. Для обложки используется адрес из карточки.

SoundCloud сравнивает доступные форматы подходящих публикаций. Сначала учитываются
исполнитель, версия и допуск ±2 с от эталона. Внутри допуска разрешённый автором
оригинал и более высокий битрейт имеют приоритет перед разницей в миллисекундах.
Форматы в поиске служат подсказкой. Перед загрузкой проверяются идентификатор,
адрес, метаданные и доступные потоки в подробной карточке. На попытку проверяется
не более трёх карточек, аудио загружается только у выбранной. При отсутствии
эталона сохраняется приоритет группы согласованных длительностей. При конфликте
тегов, длительности или отпечатка можно проверить следующую публикацию, всего
до трёх разных файлов. Явно переданный адрес другой публикацией не заменяется.

Агент по умолчанию [чередует все допущенные источники](../../docs/operations/SHARED_ACQUISITION.md#чередование-источников-загрузки).
При включённом Hitmo первый проход нового каталога результатов начинается с него.
При конфликте тегов или повреждении полностью полученного
аудиофайла он проверяет следующие подходящие варианты в порядке ранжирования.
Ошибки сети, ограничения доступа и отказ инструментов проверки не запускают перебор.
После тайм-аута поиска, передачи или общего сбоя скачивания Hitmo одна из следующих
задач может проверить тот же сайт через 15 секунд. Повторный сбой удваивает паузу
вплоть до 10 минут. Успешная проба сбрасывает задержку. При неизвестной структуре
страницы сохраняется пауза 10 минут. Ограничения доступа не вызывают быстрых проб.
Пока один работник выполняет пробу, второй использует доступные источники.
Лимит на трек — пять загрузок с Hitmo, включая первую. Если ни один файл не принят,
очередь продолжает обход ещё не проверенных источников с учётом стартовой позиции.
Среди равноценных вариантов одного битрейта файлы повторяющегося размера
проверяются позже. Совпадение размера не исключает вариант. Если в первых
64 КиБ уже есть полный ID3v2 с конфликтующими данными, загрузчик закрывает
ответ и переходит к следующей попытке. У принятого файла по-прежнему проверяются
все теги, длительность, полное декодирование и SHA-256.
Админка получает порядок источников из сообщения агента. Для проверки без сетевых
запросов передайте `--check-runtime` вместе с параметрами очереди и проверьте
`queue_sources`.

Для работы только с этими двумя источниками при наличии прав задайте в окружении
агента `ACQUISITION_ENABLE_HITMO=1`, `ACQUISITION_ENABLE_SOUNDCLOUD=1`,
`ACQUISITION_ENABLE_YOUTUBE=0`, `ACQUISITION_ENABLE_BANDCAMP=0` и не задавайте файлы
доступа Jamendo и Yandex. Укажите `ACQUISITION_NORMALIZATION_CATALOG` при наличии
проверенного каталога длительностей. Задания дискографии уже содержат длительность.
Допуск — две секунды. Подробнее в [описании проверки записей](README.md#hitmo-с-резервным-soundcloud).

## Агент общей очереди

На хосте агента используйте Python 3.12–3.14 и uv 0.12.3. В архиве оператора есть
[pyproject.toml](pyproject.toml), [uv.lock](uv.lock), исходники и [сценарий запуска](docker/run-queue.sh).
Подготовьте окружение по `uv.lock` на целевом хосте. Не копируйте `.venv` или
`site-packages` из образа либо с другой машины. Для поиска Jamendo нужен curl.
Из корня распакованного архива перейдите в каталог модуля и проверьте импорты.

```sh
cd tools/local_music_acquisition
uv run --frozen python - <<'PY'
import mutagen, requests, socks, yt_dlp
from local_music_acquisition import admin_agent, search_artwork, search_catalogues, search_inbox
PY
```

Для внешней обёртки повторите проверку её интерпретатором с теми же путями импорта.
При ошибке исправьте окружение до запуска. Сверьте `ACQUISITION_IMAGE` с проверенным
образом загрузчика и установленный `run-queue.sh` с версией из архива.
В [окружении оператора](../../docs/operations/SHARED_ACQUISITION.md#права-источников)
укажите только действующие разрешения. Флаг включения источника и запись о нём
в сообщении агента сами по себе права на загрузку не дают.

Для домашнего хоста 1.1.10 подключите
[расписание приёма медиа](NETWORK_BUDGET.md#домашний-профиль-1110) в окружении
обновлённого агента до первого запуска. Укажите один и тот же абсолютный
путь `ACQUISITION_NETWORK_BUDGET` для всех очередей. Убедитесь, что команда
`status` возвращает `profile=home`, и после пробной загрузки увеличился
`charged_bytes`. Игровой режим включает только оператор.

Запускайте один агент на каталог управления. В примере для того же окружения
подставьте действующие абсолютные пути оператора.

```sh
uv run --frozen local-music-acquire-admin-agent \
  --control-root /srv/autplay/operator/acquisition-control \
  --queue-root /srv/autplay/operator/acquisition/web-queues \
  --output-dir /srv/autplay/music-downloads-v2 \
  --launcher /usr/local/lib/autplay-acquisition/run-queue.sh
```

Папка управления должна совпадать с `AUTPLAY_RUNTIME_ACQUISITION_CONTROL_ROOT` на хосте.
Мосту нужен доступ на чтение к результатам. Пример `music-downloads-v2` не входит
в восемь корней [автоочистки Sona](../ACQUISITION_VAULT_BRIDGE.md#automatic-handoff-on-sona).
Для неё выберите уже обслуживаемый каталог, сохранив права и владельца.

## Linux / Docker / systemd

Для сборки и проверок из полного репозитория перейдите в каталог модуля.
Этап `checks` использует тесты, которых нет в архиве оператора.

```sh
docker build --target checks -f docker/Dockerfile -t autplay-acquisition:checks .
docker build --target runtime -f docker/Dockerfile -t autplay-acquisition:queue-1.1.8 .
```

Базовые образы закреплены digest, Python-зависимости — `uv.lock`. В рабочем образе
нет Chromium. Firefox используется только на этапе проверок. Образ не содержит базу AutPlay, музыку или реальные секреты.

[Служба для отдельного плейлиста](docker/autplay-acquisition.service) запускает
контейнер очереди напрямую. Не запускайте её одновременно с агентом на одном каталоге
результатов. Контейнер работает с read-only root,
непривилегированным UID/GID, ограничением CPU/RAM/PID и временной папкой. По умолчанию действует
штатный профиль seccomp Docker. Для собственного профиля укажите путь в `ACQUISITION_SECCOMP`.

Создайте `/etc/autplay-acquisition.env` с реальными абсолютными путями (значения — пример):

```ini
ACQUISITION_UID=1000
ACQUISITION_GID=1000
ACQUISITION_CPUS=6
ACQUISITION_WORKERS=2
ACQUISITION_INDEX_RECHECK_SECONDS=86400
ACQUISITION_IMAGE=autplay-acquisition:queue-1.1.8
ACQUISITION_PLAYLIST=/srv/autplay/operator/acquisition/playlist.txt
ACQUISITION_QUEUE=/srv/autplay/operator/acquisition/queue-v2
ACQUISITION_OUTPUT=/srv/autplay/music-downloads-v2
ACQUISITION_ENABLE_HITMO=1
ACQUISITION_ENABLE_SOUNDCLOUD=1
ACQUISITION_ENABLE_BANDCAMP=0
```

Каталоги очереди и результата должны существовать и быть доступны заданному UID/GID.
Указанные файлы настроек должны существовать до запуска. Mount использует `--mount`,
поэтому отсутствующий файл не превращается автоматически в пустую директорию.

После проверки путей, образа и остановки старого загрузчика установите новую службу:

```sh
sudo install -m 0644 docker/autplay-acquisition.service /etc/systemd/system/
sudo install -D -m 0755 docker/run-queue.sh /usr/local/lib/autplay-acquisition/run-queue.sh
sudo systemctl daemon-reload
sudo systemctl enable --now autplay-acquisition.service
journalctl -u autplay-acquisition.service -n 30 --no-pager
```

systemd повторяет временно незавершённую очередь каждые 60 секунд. Завершение и конфигурационные
ошибки не порождают бесконечный перезапуск; политика соответствует
[RestartPreventExitStatus](https://www.freedesktop.org/software/systemd/man/latest/systemd.service.html#RestartPreventExitStatus=).
Остановка службы ждёт сохранения текущих результатов; после превышения лимита следующий запуск
восстановится по последним квитанциям. После исправления конфигурации используйте `systemctl restart`.

## Переход со старого загрузчика

Старые MP3 и старые журналы не изменяются. Их 12-значные отпечатки не являются полноценными
доказательствами целостности и автоматически не принимаются за квитанции новой очереди.
Перед запуском полного старого плейлиста нужно на доступном сервере сопоставить существующие
файлы и строки по метаданным и полным SHA-256, затем сформировать остаток очереди. До этого
шаблон службы не следует запускать на полном плейлисте, иначе уже скачанные ранее треки
могут быть получены повторно. Доступ к серверу необходим для этой сверки и живого smoke-test.

## Additional music sources

Add `--enable-soundcloud --soundcloud-rights-confirmed` and
`--enable-bandcamp --bandcamp-rights-confirmed` to the acquisition command to include these
sources. In the queue, SoundCloud follows Hitmo directly when both are enabled.
They use the same normalization catalog, durable
queue, receipt verification and retry policy. They need no additional dependencies or browser.
Bandcamp uses artist-enabled free original files; paid account downloads are not supported.
See [provider behavior and examples](README.md) for availability and format rules.

## Generic operator launcher

`docker/run-queue.sh PLAYLIST QUEUE_DIRECTORY MUSIC_DIRECTORY [acquisition options]`
starts the verified container for any TXT playlist. It enables SoundCloud and Bandcamp in
addition to Hitmo; Jamendo is enabled when its client ID file is configured. YouTube retains
the server default (disabled). `ACQUISITION_ENABLE_HITMO`, `ACQUISITION_ENABLE_YOUTUBE`,
`ACQUISITION_ENABLE_SOUNDCLOUD` and `ACQUISITION_ENABLE_BANDCAMP` accept `0` or `1` to select
sources for a particular run. No playlists, track corrections or
user catalog entries are built into the image or launcher.

The launcher defaults to a six-CPU quota (`ACQUISITION_CPUS=1..64`), not six dedicated cores.
`ACQUISITION_WORKERS=1..4` separately controls concurrent tracks (default 2). Each provider
remains serialized. Compare throughput and cgroup throttling before increasing workers;
the container memory limit remains 2 GiB. These settings take effect on the next launch;
changing them does not resume a paused queue.

## Download index and performance checks

`/music/.download-index.sqlite3` is a disposable SQLite index keyed by the existing SHA-256
of normalized artist, title and album. Unicode NFKC, case folding and whitespace normalization
retain compatibility with existing receipts. Track versions, featured artists and distinct albums
remain distinct. Reviewed spelling corrections still come from the normalization catalog.

The first encounter with an existing receipt verifies its full audio hash. Later lookups use
the primary key and compare receipt/file identity, size, modification time and change time.
Changed files and entries older than `--index-recheck-seconds` (default 86400, maximum one day)
are hashed again. Set this option to 0 for full verification on every run. Metadata caching cannot
detect silent disk corruption without metadata changes until the next full check.
`queue verify` forces full verification now without network access or clearing the pause marker.

Only artifacts published by the queue and backed by valid receipts enter this index. New queues
sharing the same output directory reuse it. Legacy loose audio files or files in another output
directory still require explicit reconciliation; matching a filename alone is not sufficient.
Deleting the cache while the worker is stopped is safe: verified receipts rebuild it on demand.
A corrupt/unwritable cache falls back to full verification and reports `unavailable`; it never
marks an unverified file downloaded. This cache is not the AutPlay library database or Vault.

`/queue/runtime.json` contains aggregate metrics from the latest completed pass: actual provider
requests, misses, failures, downloads, cooldown skips, time inside provider calls (including audio
validation), time waiting for provider locks, and index hits/full checks. No artist names, URLs or
credentials are included. It is a completed-pass snapshot, not a live speed counter.

Run this from the acquisition environment on both machines for a comparable baseline:

```sh
python -m local_music_acquisition.diagnostics
python -m local_music_acquisition.diagnostics --network
python -m local_music_acquisition.diagnostics --network --proxy-url socks5h://127.0.0.1:10808
```

The optional network probes request only public page headers, without redirects, cookies or
environment proxy settings. The explicit SOCKS proxy must already be running; diagnostics never
start Xray. Reports contain tool versions, logical/affinity CPU counts, container cgroup quota and
throttling counters when available, HTTP status and header latency. Homepage success does not
prove that media URLs are downloadable or measure track throughput.

For the server comparison, first record CPU topology, affinity and cgroup limits: host core count
and the container's quota are different quantities. Then use the same provider versions and
authorized sample on both machines, comparing tracks/hour, provider times, network errors and
the change in throttling counters. Keep the production queue paused until an explicit resume.

Set `ACQUISITION_IMAGE` to the tested image ID. Optional settings are
`ACQUISITION_SECCOMP` (custom local profile), `ACQUISITION_JAMENDO_ID`,
`ACQUISITION_NORMALIZATION_CATALOG` and `ACQUISITION_SOURCE_CATALOG`. Catalogs are mounted
read-only. Without explicit catalog settings the CLI looks for the usual catalog filenames
inside the music directory. Run only playlists for which the configured source rights apply.

`ACQUISITION_SOUNDCLOUD_CLIENT_ID` optionally mounts the public SoundCloud client ID file
read-only. Prepare it with `local-music-acquire soundcloud-client-id --output PATH` in a network
where the SoundCloud homepage is reachable, then transfer it with mode `0600`. This is portable
source configuration, independent of playlists; refresh it if SoundCloud rotates the web client.

Add `--check-runtime` for a configuration check without downloading.
Use a separate queue for a new or corrected playlist. Existing queues retain their saved
budgets and receipts. Files from the legacy downloader must be reconciled separately before
using their full playlist as new queue input.

## On-demand Xray for acquisition

Proxy use is opt-in per provider: `--yt-dlp-requires-proxy`,
`--soundcloud-requires-proxy`, and `--bandcamp-requires-proxy`. Search, metadata,
and audio requests for each selected provider use the same SOCKS5 transport.
External network downloaders (including implicit FFmpeg HLS fallback) are rejected
for proxied requests, because FFmpeg cannot honor this SOCKS transport. Unsupported
streams fail through the provider's normal error path; local FFmpeg processing remains available.
Jamendo, Hitmo and Yandex retain their direct transports. No system proxy,
TUN, routing, iptables or proxy environment variables are configured.

```sh
local-music-acquire /input/playlist.txt --output-dir /music --queue-dir /queue \
  --disable-jamendo --disable-hitmo --disable-yt-dlp \
  --enable-soundcloud --soundcloud-rights-confirmed --soundcloud-requires-proxy \
  --enable-bandcamp --bandcamp-rights-confirmed --bandcamp-requires-proxy \
  --xray-binary /usr/local/bin/xray \
  --xray-config /usr/local/etc/xray/config.json \
  --xray-proxy-url socks5h://127.0.0.1:10808 \
  --xray-startup-timeout 15 --xray-idle-timeout 60 --xray-stop-timeout 5
```

The CLI creates one manager without launching Xray. The first selected provider
starts the existing binary with `run -config PATH` and waits for the configured
loopback port. Concurrent provider calls hold leases on that child process.
The last lease starts the idle timer; a new lease cancels it and reuses Xray.
CLI exit stops the child immediately, without waiting for the idle timeout.
SIGINT/SIGTERM stop scheduling and allow bounded active work to finish before
cleanup. A child ignoring termination is killed by its retained process handle
after the stop timeout and reaped. Uncatchable SIGKILL cannot run Python cleanup;
the container's init/runtime owns final process cleanup in that case.

An external listener is rejected with `xray_port_in_use`; it is never adopted or
killed. Startup/readiness failures become stable errors of the affected provider
and follow the existing per-track fallback/retry policy. Binary/config paths and
raw child output are absent from diagnostics. The existing Xray config is never
printed, copied into the image or rewritten. `--check-runtime` checks file
availability without starting Xray or making network requests.

В проверенном профиле QA на Sona для очереди включены четыре маршрута.
Укажите действующие пути к Xray в окружении запуска.

```ini
ACQUISITION_PROXY_PROVIDERS=yt_dlp,soundcloud,bandcamp,jamendo
ACQUISITION_XRAY_BINARY=/usr/local/bin/xray
ACQUISITION_XRAY_CONFIG=/path/to/existing/xray-client.json
ACQUISITION_XRAY_PROXY_URL=socks5h://127.0.0.1:10808
ACQUISITION_XRAY_STARTUP_TIMEOUT=15
ACQUISITION_XRAY_IDLE_TIMEOUT=60
ACQUISITION_XRAY_STOP_TIMEOUT=5
```

Для каждого разрешённого источника отдельно проверьте его включение. Сохраните
`ACQUISITION_SOUNDCLOUD_CLIENT_ID` и `ACQUISITION_JAMENDO_ID` с путями к защищённым
файлам клиентов. В очереди Jamendo параметр `--jamendo-requires-proxy` направляет
через прокси только загрузку разрешённого файла после повторной проверки права.
API каталога Jamendo работает напрямую. Для обложек интернет-поиска на хосте
прокси обязателен для перечисленных источников, включая Jamendo.

Если конфигурации нужны геоданные, укажите каталог в `ACQUISITION_XRAY_ASSETS`.
Загрузчик подключает файлы только для чтения. Проверьте, что его UID может выполнить
Xray и прочитать конфигурацию. Отключите запись журналов в файлы либо направьте их
во временный каталог tmpfs. Адрес `127.0.0.1:10808` в контейнере очереди доступен
его процессам без публикации порта. Для [поиска на хосте](../../docs/operations/SHARED_ACQUISITION.md#миниатюры-в-интернет-выдаче)
проверьте отдельный локальный адрес прокси.

During deployment, retire only the old manually managed SOCKS client and its
startup mechanism, if any. A separate Xray server may use another config and must
remain independent. This code does not control systemd or terminate external
Xray processes. For native execution, the old client must release the configured
port. Select the existing client config with the loopback SOCKS inbound; do not
assume the default systemd Xray config belongs to that client.

Implementation references: [Xray command line](https://xtls.github.io/en/document/command),
[Requests SOCKS and remote DNS](https://requests.readthedocs.io/en/stable/user/advanced/#socks).

## Два этапа проверки записи для Hitmo и SoundCloud

Проверка включается явно. Запускайте один процесс проверки для общей очереди.
Нужны серверное окружение, FFmpeg с поддержкой Chromaprint и закрытые каталоги на
локальном диске. Оба процесса очереди и проверки должны иметь доступ к каталогу
обмена. Ключи и рабочее состояние проверки доступны только серверу.

```sh
export AUTPLAY_ACOUSTID_CLIENT_KEY_FILE=/run/secrets/acoustid-client
export AUTPLAY_ACOUSTID_USER_KEY_FILE=/run/secrets/acoustid-user
python -m autplay.entrypoints.acoustic_queue --exchange /private/exchange \
  --state /private/verifier --catalog /private/editions.json
```

Формат каталога совпадает с `recording_audit --catalog`. Каждая строка массива JSON
содержит `artist`, `title`, `album`, `duration_seconds`, `isrc`, `source`.
Используйте независимые сведения об изданиях. Пустой массив оставляет распознавание,
но исключает автоматическое назначение эталонов.

1. В окружении загрузчика задайте `AUTPLAY_ACOUSTIC_EXCHANGE=/private/exchange`.
   После локальных проверок он передаёт кандидата серверу. Во внешний
   сервис уходят отпечаток первых 120 секунд и длительность. Явная минусовка или
   уверенное несовпадение исполнителя запускают перебор. У Hitmo действует прежний
   бюджет, у SoundCloud максимум три разных файла. Прямой URL не подменяется.
   При недоступности процесса срабатывает ошибка очереди. Если AcoustID не отвечает
   или запись неизвестна, файл остаётся без подтверждения. Запрос не повторяют
   для готовых квитанций при возобновлении очереди.
   При обычном запросе явная концертная пометка в названии или версии в тегах
   запускает перебор. Для неопознанной записи от 24 секунд до 10 минут дополнительно
   проверяются начало и конец. Признаки шума зала в шести и более окнах суммарно
   и минимум в двух с каждой стороны дают `suspected_live` и переход к следующему
   файлу. Это эвристика, она не определяет исполнителя или наличие кавера.
   Она не применяется к подтверждённым совпадениям и явным запросам live.
2. Фоновая проверка сверяет официальный релиз, связи записи и произведения в обе
   стороны через MusicBrainz, ISRC, длительность и сигнал. Оценка AcoustID от 0,98
   необходима, но сама по себе недостаточна. Сомнительные версии, каверы и записи
   с предупреждениями о шуме или эхе не становятся эталонами. Кэш MusicBrainz
   действует 30 дней. После штатной остановки процесс завершает текущие проверки.
3. В окружении `tools/acquisition_vault_bridge.py` задайте
   `AUTPLAY_ACOUSTIC_STATE=/private/verifier`. Подключите каталог только для чтения.
   После проверки коммита, SHA-256 и связи с аудиовариантом мост сохраняет
   Chromaprint в `vault.audio_fingerprint` с версией `acoustid-120s-v1`.
   Идентификаторы и оценка хранятся в `quality_flags.recording_reference`.
   Повторное выполнение сохраняет существующую запись. Сама очередь библиотеку
   не изменяет. Обычная загрузка явно запрошенных песен и запрет каверов
   для расширения избранного остаются разными правилами.

Храните результаты и отпечатки в закрытом каталоге. В `pending` временно лежат
копии звука до окончания анализа. После успешного импорта можно архивировать
файлы попыток из `attempts` и итоговые решения из `reviews`. Никогда не передавайте
загрузчику доступ на запись к этим каталогам.

### Обмен на одном диске и повторное использование эталонов

Разместите каталог обмена внутри приватного тома результатов, например
`AUTPLAY_ACOUSTIC_EXCHANGE=/music/.verification`. Создайте его до запуска
загрузчика. Параметр `--exchange` процесса проверки должен указывать на этот же
каталог с его стороны. При двух разных точках монтирования даже один и тот же
диск может потребовать копирования.

На одном томе загрузчик создаёт временную жёсткую ссылку на файл. Для источников
на другом томе он копирует его потоком и считает SHA-256 за один проход.
Hitmo считает SHA-256 при получении HTTP-ответа. Проверяющий процесс сверяет
хеш при записи собственной изолированной копии для фонового анализа.
Сверка исходного файла и квитанции очередью сохраняется.

Передайте `--reuse-vault` процессу `autplay.entrypoints.acoustic_queue`
с обычными настройками подключения серверного воркера к PostgreSQL.
Достаточно доступа на чтение к `vault.vault_object`, `vault.audio_variant`
и `vault.audio_fingerprint`. У загрузчика доступа к PostgreSQL нет.

Сервер использует сохранённый Chromaprint версии `acoustid-120s-v1` только
для подтверждённого файла с теми же SHA-256 и размером, подходящими длительностью,
исполнителем, названием и ISRC независимого каталога. Удалённые и невалидные
варианты исключены. Изменение байтов, конфликт идентификаторов или недоступность
базы возвращают полную проверку через AcoustID. Отсутствие свежего ответа
AcoustID при совпадении с Vault отражается в журнале через поле `vault_proof`.
Теги, шум и эхо проверяются заново. Без флага сервер работает без подключения к базе.

### Концертные версии и битрейт эталона

Перед публикацией сервер проверяет конкретную запись MusicBrainz. Учитываются
атрибут `live` у связи исполнения с произведением, пометка в пояснении к записи
и явное обозначение концертной версии в названии. Название альбома само по себе
ничего не решает. Нужны совпадение названия и исполнителя, оценка AcoustID от 0,98
и расхождение длительности не более двух секунд либо точное совпадение с Vault.
Если несколько уверенных совпадений указывают на разные версии, длительности
одной из них недостаточно для отказа. Статус проверки хранится в `version_check`.

Для запроса студийной песни подтверждённая концертная запись даёт `wrong_version`.
Оба источника используют существующий перебор кандидатов. Прямой запрос концертной
версии эта проверка не отклоняет. При неопределённой версии или недоступности
каталога файл может попасть в очередь без назначения эталоном.

Только для эталонов действует порог **192 000 бит/с**. FFprobe читает битрейт
первого аудиопотока одновременно с тегами. Битрейт контейнера и данные поисковой
карточки не заменяют измерение. Проверка выполняется и при сохранении, и при
чтении эталона из Vault. Если битрейт неизвестен или ниже порога, запись остаётся
доступной для прослушивания, но не подтверждает другие загрузки. Существующие
записи Vault не удаляются.

### Поиск по всей странице Hitmo и проверка расхождений

При загрузке по HTTP проверяются все видимые строки полученной страницы в пределах
лимита HTML 2 МиБ. Сначала выбираются совпадения по исполнителю, названию, версии
и длительности, затем по битрейту. Ограничения предпросмотра и CDP не влияют на этот
путь. Лимит в пять файлов на запрос общий для двух адресов и всех вариантов поиска.
При уверенном конфликте исполнителя в журнале AcoustID остаётся `artist_conflict`,
а загрузчик переходит к следующему кандидату.

Для запроса без закреплённого альбома и идентификатора каталога после исчерпания
точных вариантов сервер может проверить ещё до двух близких по времени файлов
в рамках общего лимита. Нужны оценка AcoustID от 0,99 и однозначная связь по ISRC
с конкретной записью MusicBrainz на официальном издании. От её длительности и файл,
и первоначальный ориентир могут отличаться максимум на две секунды каждый.
Укороченные радиоверсии, концертные исполнения и каверы это правило не разрешает.
При отсутствии подтверждения сохраняется обычный допуск в две секунды.
Исходный ориентир сохраняется. Квитанция содержит `duration_evidence` с SHA-256,
ISRC, идентификатором MusicBrainz и обеими контрольными длительностями.
По этому пути файл не становится эталоном Vault.

Для файла, уже полностью декодированного Hitmo и сверенного сервером по SHA-256,
очередь повторно измеряет длительность и проверяет полный хеш опубликованных байтов.
Повторное декодирование пропускается только для совпавшего файла в том же задании.

У некоторых MP3 перед ID3v1 встречается оборванный заголовок Lyrics3.
В приватном временном файле удаляются только 15 байт `LYRICSBEGININD0`, если
размер ID3v2 и счётчик байтов Info/Xing однозначно подтверждают границу аудио.
После этого заново вычисляется SHA-256 и выполняется полное декодирование.
При других повреждениях остаётся обычный отказ и перебор следующих кандидатов.

## Длинные записи в очереди

Для треков длиннее 20 минут нужна длительность из входного каталога или плейлиста.
Допустимое отклонение от неё составляет 2 секунды, верхняя граница эталона — 2 часа.
Длительность, которую сообщает сам источник аудио, не заменяет эталон.
Hitmo и SoundCloud проверяют повторение записи по всему файлу.
Для длинных записей очередь дополнительно отсеивает явные пометки сборников и повторов.
Ограничение размера файла остаётся в силе. Мост Vault должен поддерживать ту же
политику при чтении квитанции.

## Обновление основной версии записи в Vault

При поступлении нового файла мост проверяет уже доступные записи владельца.
Он сопоставляет исполнителя и название после нормализации, допускает расхождение
длительности до двух секунд и проверяет отпечаток первых 120 секунд. Для нового
кодирования требуется завершённая акустическая проверка в `AUTPLAY_ACOUSTIC_STATE`.
При неоднозначности или нехватке подтверждений квитанция получает `NEEDS_REVIEW`.
Совпадение SHA-256 с основной версией позволяет использовать её повторно.

После приёма в Vault мост сравнивает два полных отпечатка Chromaprint.
Порог совпадения составляет 92% в целом и 88% в каждой трети. При равном числе
каналов и одном кодеке MP3, AAC, Opus или Vorbis допускается автоматическое
повышение битрейта минимум на 5% до уровня от 192 кбит/с. Частота дискретизации
должна быть не ниже меньшего из двух значений — частоты предыдущего файла и
44,1 кГц. Это правило выбора кодирования, а не измерение качества мастера.

Мост обновляет только собственный автоматический выбор. Предыдущий файл остаётся
в Vault. Идентификаторы записи, элемента библиотеки и ранее опубликованной ссылки
каталога сохраняются. Механизм не объединяет уже созданные дубли и не публикует
частные записи. Для строгого эталона сохраняются отдельные требования к ISRC и
MusicBrainz. У неоднозначной записи статус эталона не появляется при смене битрейта.
