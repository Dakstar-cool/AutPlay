# Обновление и воспроизведение в QA 1.1.7

Для воспроизведения проверки нужен одноразовый эмулятор Android 11 без PIN,
с вымышленными данными и отдельным пакетом `app.autplay.qa.musicshare`.
В командах Bash переменная `avd` содержит серийный номер выбранного эмулятора.
Проверьте его имя через `adb -s "$avd" emu avd name`. На личном телефоне эти
проверки не запускают. Тесты меняют очередь, содержимое базы и состояние экрана.

## Установка поверх 1.1.6 без сети

1. Из тега `v1.1.6` и текущих исходников в отдельных каталогах соберите
   `:apps:android:assembleDebug` и `:apps:android:assembleDebugAndroidTest`
   с параметрами `-Pautplay.qaSideBySide=true -Pautplay.qaAppLinksHost=qa.example.invalid`.
   Проверьте ID пакетов, номера приложения 55 и 56, одинаковую подпись QA
   через `apksigner verify --print-certs` и хеши всех четырёх APK.
2. Включите авиарежим и отключите Wi-Fi на эмуляторе. Убедитесь, что
   `adb -s "$avd" shell dumpsys connectivity` показывает
   `Active default network: none`. Установите приложение и тестовый APK версии 1.1.6.
3. Запустите первую часть [проверки службы](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackServiceProcessStageTest.kt).
   Она создаёт три тестовые записи, меняет порядок, перематывает трек и ждёт
   сохранения позиции. Дождитесь `OK (1 test)`, откройте приложение, остановите
   процесс и проверьте, что у пакета больше нет PID.

```bash
pkg=app.autplay.qa.musicshare
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
stage=app.autplay.playback.PlaybackServiceProcessStageTest
adb -s "$avd" shell am instrument -w -e l1ProcessStage true \
  -e class "$stage#stage1_seedServiceAndWaitForPeriodicCheckpoint" "$runner"
adb -s "$avd" shell am start -W -n "$pkg/app.autplay.MainActivity"
adb -s "$avd" shell am force-stop "$pkg"
adb -s "$avd" shell pidof "$pkg"
```

4. Установите поверх обе части 1.1.7 через `adb -s "$avd" install -r -t -g`
   с путём к каждому APK. Сохраните данные приложения. Снова проверьте
   отсутствие сети, выполните вторую часть и запустите приложение.

```bash
adb -s "$avd" shell am instrument -w -e l1ProcessStage true \
  -e class "$stage#stage2_verifyServiceRestoresPersistedQueueAfterFreshConnection" "$runner"
adb -s "$avd" shell am start -W -n "$pkg/app.autplay.MainActivity"
adb -s "$avd" shell am instrument -w -e class \
  app.autplay.LegacySocialDeliveryTest#installedAppHasNoPushIngressAndRetainsMediaServices "$runner"
```

5. Проверьте оба результата `OK (1 test)` и запуск со статусом `ok`.
   Служба должна восстановить порядок 72, 78, 77, позицию от 10 секунд,
   повтор всей очереди и выключенное перемешивание. Проверка манифеста
   подтверждает отсутствие входящей доставки и наличие служб плеера и скачивания.
   Она не проверяет отключение действующей подписки у внешнего распространителя.
   Верните исходные настройки сети даже при сбое.

## Свайпы в открытом плейлисте

Установите оба QA APK 1.1.7 на чистый эмулятор Android 10 или 11. Включите экран
и снимите блокировку. [Проверка](../../apps/android/src/androidTest/kotlin/app/autplay/OfflineLibraryScreenTest.kt)
создаёт два тестовых WAV и плейлист с тремя записями. Первая и последняя
записи ссылаются на одну песню.

```bash
runner=app.autplay.qa.musicshare.test/androidx.test.runner.AndroidJUnitRunner
suite=app.autplay.OfflineLibraryScreenTest
adb -s "$avd" shell am instrument -w -e class \
  "$suite#miniPlayerSwipesAtBothEndsOfAnOpenPlayingPlaylist,$suite#miniPlayerSwipesThroughThePlayingAndPausedQueue,$suite#shufflePlaylistPlaysAllOccurrencesAndPreservesSavedOrder" \
  "$runner"
```

Ожидается `OK (3 tests)`. При выключенном повторе свайп вправо на первой
записи и влево на последней сохраняет идентификатор записи Media3 и сеанс
прослушивания. Позиция продолжает расти. Внутри очереди свайпы переключают
запись, плейлист остаётся открытым, его исходный порядок сохраняется.

## Дополнительные режимы

На том же эмуляторе включите экранную клавиатуру при подключённой аппаратной.
Сохраните прежнее значение `show_ime_with_hard_keyboard` для восстановления.
Тест удаления вводит вымышленные значения и вызывает только локальный обработчик.

```bash
adb -s "$avd" shell am instrument -w -e verifyDeletionIme true \
  -e class app.autplay.ui.profilepairing.AccountDeletionCardTest "$runner"
adb -s "$avd" shell am instrument -w -e verifyLibraryIme true \
  -e class app.autplay.OfflineLibraryScreenTest#fiveLocalSearchKindsOpenMatchingResultsAndKeepTheQuery "$runner"
```

Верните настройку клавиатуры. Для теста очереди включите разблокировку
свайпом без PIN. В режиме `lockPlaybackAvd` тест проверяет, что при двух
блокировках в очереди из 50 записей позиция продвигается, а название и
обложка соответствуют текущему треку.

```bash
adb -s "$avd" shell am instrument -w -e lockPlaybackAvd true \
  -e class app.autplay.playback.PlaybackQueueArtworkTest "$runner"
```

После [проверок двух клиентов](WAVE_ACTIVITY_DEVICE_TEST.md) сохраните
журналы и хеши, проверьте снятие временных перенаправлений ADB, удалите
оба QA-пакета с выделенного эмулятора и удалите временный эмулятор.

## Исходные записи и повторное открытие альбома

Запускайте каждый сценарий на отдельной чистой установке QA. Здесь `device` —
серийный номер выделенного устройства, `runner` — тот же AndroidJUnitRunner.
Убедитесь, что на устройстве ещё нет QA-пакетов. Установите оба APK,
сверьте SHA-256 и версию. После каждой проверки удалите установленные
пакеты вместе с кешем, в том числе при ошибке.

[Тест альбома](../../apps/android/src/androidTest/kotlin/app/autplay/ui/AlbumReopenTest.kt)
по умолчанию использует вымышленное издание. Для проверки конкретных подписей
передайте в `-e albumFixture` URL-safe Base64 от JSON в UTF-8 с полями
`albumTitle`, `albumArtist`, `trackTitle` и числовым `durationMs`.
Аргумент `-e captureHome true` сохраняет в кеше QA снимки компонента
`album-reopen-before.png`, `album-reopen-after.png` и `album-reopen-cached.png`.
При задержке ответа 12 секунд строка должна вызывать обработчик выбора трека.
После повторного открытия должна сохраниться одна строка при одном HTTP-запросе.
Ответ издания формирует MockWebServer. Внешняя обложка и воспроизведение
по нажатию в эту проверку не входят.

```bash
adb -s "$device" shell am instrument -w -e captureHome true \
  -e class app.autplay.ui.AlbumReopenTest "$runner"
```

[Тест перемотки](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackLoadingRegressionTest.kt)
читает файл из закрытого кеша QA. Используйте разрешённую для тестов запись
AAC/ADTS или MP3 длительностью от 145 до 600 секунд, размером до 32 МиБ.
Задайте `audio` как путь к ней, `codec` как `aac` или `mp3`, `ms` как
длительность в миллисекундах, `sha` как ожидаемый SHA-256 в нижнем регистре.
Сверьте хеш до запуска. Тест отдельно проверит его в приложении.

```bash
set -eo pipefail
pkg=app.autplay.qa.musicshare
base64 < "$audio" | adb -s "$device" shell -T -e none \
  "run-as $pkg sh -c 'base64 -d > cache/qa-original.audio'"
actual=$(adb -s "$device" shell run-as "$pkg" sha256sum cache/qa-original.audio | cut -d' ' -f1)
test "$actual" = "$sha"
adb -s "$device" shell am instrument -w -e originalCodec "$codec" \
  -e originalDurationMs "$ms" -e originalSha256 "$sha" \
  -e class app.autplay.playback.PlaybackLoadingRegressionTest#originalVaultAudioSeeksAndContinuesAcrossTheReportedInterval "$runner"
```

Локальный HTTP-сервер возвращает исходные байты с известным размером
и поддержкой диапазонов. Проверьте `OK (1 test)` и строку `OriginalAudioQA`.
Медиасессия должна разрешить перемотку на 2:08. Служба и Media3 должны
продолжить ту же запись до 2:17. Допуск в 5% для оценки длительности
задан только в этом тесте.

### Обложка и многодисковое издание

Для каждого из двух сценариев используйте закрытый кеш изолированной QA.
Вставьте разрешённые данные через `run-as` и проверьте SHA-256 перед запуском,
как в тесте перемотки. Входной файл размером до 2 МиБ тест удалит сразу после
чтения. Не сохраняйте снимки частных обложек.

- `originalCoverAppearsAboveTheSavedAlbumTitle` принимает `cache/qa-cover.jpg`
  для «СУДОРОГИ» Tenebrax. Нужен готовый JPEG до 500 × 500 пикселей. Тест
  проверяет байты файла, выбранного альбомом, и сравнивает цвета на экране
  по 256 участкам. До удаления QA можно прочитать размеры и среднюю ошибку
  из `cache/qa-cover-result.json`.
- `sameTitleOnTwoDiscsPlaysLikesAndDownloadsOnlyTheSelectedVersion` принимает
  `cache/qa-edition.json` с ответом Sona для
  [издания «Последний герой»](https://musicbrainz.org/release/80daf4d2-4718-4527-ad31-500c4fbe218f).
  Нужны три диска с 10, 10 и 6 позициями. [Тестовый сервер](../../apps/android/src/androidTest/kotlin/app/autplay/CatalogEditionProof.kt)
  работает на телефоне. Доступны только две тестовые записи с названием
  «Спокойная ночь». Тест выбирает вторую, проверяет очередь, лайк и SHA-256
  скачанного аудио при чтении кеша без доступа к источнику.

Подставьте имя одного метода в `method` и запустите проверку с соответствующим файлом.

```bash
adb -s "$device" shell am instrument -w -e privateSamples true -e albumAcceptance true \
  -e class "app.autplay.OfflineLibraryScreenTest#$method" "$runner"
```

## Авторизации Android в профиле

В профиле откройте «Входы на устройствах Android из списка». Счётчик включает
действующие входы для показанных установок. Сервер сначала выбирает
регистрации без отзыва и действующие сеансы. В каждой из этих групп текущая
запись идёт первой. В ответ помещается до 100 регистраций или 200 сеансов
в пределах 64 КиБ на каждый список. Если самих действующих записей больше,
счётчик охватывает только показанную часть. Список берётся из
`/account/devices` и `/account/sessions` при обновлении профиля. Установки
с одинаковой подписью разделяются по ID. У текущей установки есть пометка
«этот телефон», у остальных указаны дата регистрации, если она известна,
и последние шесть символов ID. Время последней отметки относится к регистрации
или синхронизации установки. По нему нельзя определить, играет ли музыка.

[Тест экрана](../../apps/android/src/androidTest/kotlin/app/autplay/ui/profilepairing/ProfilePairingScreenTest.kt)
проверяет четыре установки с одинаковым названием и наличие кнопки
отключения у другой установки. Реальные сеансы для проверки не нужны.

```bash
adb -s "$device" shell am instrument -w \
  -e class app.autplay.ui.profilepairing.ProfilePairingScreenTest#fourAuthorizationsKeepIdenticalNamesSeparateAndShowLastActivity,app.autplay.ui.profilepairing.ProfilePairingScreenTest#signedInAccountShowsSignOutAndDistinguishesReinstallFromCurrentPhone "$runner"
```

## Проверка имён исполнителей

В чистой QA с параметром `-e privateSamples true` запустите
[проверку плеера](../../apps/android/src/androidTest/kotlin/app/autplay/OfflineLibraryScreenTest.kt)
и [проверку связей Room](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/ArtistIdProjectionTest.kt).
Используйте тестовое аудио с согласованной громкостью устройства.

```bash
adb -s "$device" shell am instrument -w -e privateSamples true \
  -e class app.autplay.OfflineLibraryScreenTest#embeddedDuetReplacesSoloTagOnAnExistingTrack,app.autplay.data.local.ArtistIdProjectionTest#legacyTsoiAndKinoCreditLinksToBothExistingSoloPages "$runner"
```

В первом сценарии к ранее добавленному треку «Спокойная ночь» дважды применяются
встроенные метаданные с подписью «Виктор Цой/группа Кино». Проверьте два перехода
из плеера, по одной общей записи в обеих дискографиях и выдаче поиска, отдельные
сольные записи и одну карточку AC/DC. Во втором сценарии ID для нового каталога
получены из идентификаторов MusicBrainz. Подтверждённая связь имеет приоритет
перед разбором текста. По одному названию трека восстанавливать её нельзя.

## Поиск через Sona и рейтинг исполнителя

[Проверка сетевого каталога](../../apps/android/src/androidTest/kotlin/app/autplay/ui/DiscoveryHttpDeviceTest.kt)
использует чистый QA-пакет, экран поиска и экраны деталей Compose.
Тестовый код передаёт выбранную цель между экранами и отдельно открывает
карточку из медиатеки. Сетевой клиент Android, обработчики Sona, декодирование
и кеш Room участвуют в проверке. Подготовьте изолированный стенд Sona
на `127.0.0.1:18542` с вымышленным сеансом `qa-discovery`.
Ответы внешних систем задайте в адаптере стенда. Не подключайте к нему
рабочие службы, учётные записи и источники аудио.

Тест использует UUID с префиксом `11700000-0000-4000-8000-`.
Последняя группа — число из таблицы, дополненное нулями слева до 12 цифр.

| Объект | ID каталога | ID в медиатеке | Условие |
| --- | --- | --- | --- |
| Nova Atlas | 1 | 31 | Поиск `Nova` по исполнителям |
| Nova Passage | 2 | — | Альбом Nova Atlas от 14 марта 2025 года |
| Northbound | 11 | 41 | 8 300 публичных прослушиваний |
| Daybreak | 12 | 42 | 1 200 публичных прослушиваний |
| After Hours | 13 | — | Нет счётчика |

В сводке исполнителя отдайте записи в порядке 13, 12, 11. Привязка
локальных записей в рейтинге доступна только по ID 31. Для публичной
карточки с ID 1 стенд должен разрешить имя Nova Atlas. На первом диске
издания идут Northbound и Daybreak, на втором снова Northbound.
Сначала проверьте свободный порт и установите перенаправление только
для выбранного эмулятора.

```bash
pkg=app.autplay.qa.musicshare
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
suite=app.autplay.ui.DiscoveryHttpDeviceTest
adb -s "$device" reverse --no-rebind tcp:18542 tcp:18542
adb -s "$device" shell am instrument -w -e discoveryHttp live -e class "$suite" "$runner"
adb -s "$device" reverse --remove tcp:18542
```

Дождитесь `OK (1 test)` и сверьте журнал ответов Sona. Остановите
временный сервер и убедитесь, что перенаправление снято. Сохраните
данные QA приложения для второго этапа.

```bash
adb -s "$device" shell am force-stop "$pkg"
adb -s "$device" shell am instrument -w -e discoveryHttp cached -e class "$suite" "$runner"
```

Во втором запуске ожидается `OK (1 test)` с тем же порядком 11, 12, 13
для превью и полного списка. В кешированных документах должны совпасть
содержимое и время сохранения. Оба пути к изданию должны приводить к
одному ID и трём позициям. Удалите установленные QA-пакеты и снимите
временное перенаправление даже при прерывании проверки.

## Выбор записи во время выхода из волны

Используйте одноразовый QA-пакет с пустой базой. Тесты очищают свою базу
до и после каждого сценария. Убедитесь, что приложение видит активное
подключение. Внешняя учётная запись не нужна. Параметр `privateSamples`
оставляет звуковые примеры внутри тестового пакета. В базе QA для них
смоделирован постоянный доступ на чтение. В системную медиатеку записи
не добавляются.

```bash
pkg=app.autplay.qa.musicshare
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
suite=app.autplay.OfflineLibraryScreenTest
cases="$suite#waveExitDisconnectKeepsPlayingAndAllowsRetry,$suite#queueRowDuringWaveExitBeatsLateRanking"
adb -s "$device" shell am instrument -w -e privateSamples true -e class "$cases" "$runner"
adb -s "$device" shell am instrument -w -e class \
  app.autplay.playback.PlaybackServiceLifecycleTest#pausedQueueSelectionStartsExactDuplicateAtZeroAndRejectsStaleIds "$runner"
```

[Проверки выхода из рока](../../apps/android/src/androidTest/kotlin/app/autplay/OfflineLibraryScreenTest.kt)
разрывают соединение с локальным сервером в середине ответа на «×»
или задерживают ответ до нажатия на третью строку очереди. В первом
случае текущая запись должна продолжать играть, а новая попытка должна
запустить персональную очередь. Во втором случае ID выбранной записи
должен совпадать в сервисе, Media3 и Room, а позиция должна расти и после
ответа. Выключать сеть телефона не требуется.

[Проверка дубликатов](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackServiceLifecycleTest.kt)
создаёт порядок A, B, A и ставит первую запись на паузу на 12-й секунде.
Команды для старой очереди и отсутствующей записи должны сохранить паузу
и позицию. Нажатие на третью запись запускает её с начала без перестановки
очереди. После проверки удалите оба QA-пакета.

## Защищённые окна и кольца на физических телефонах

Используйте только отдельную QA-установку без профилей. Для проверки защиты
окон нужна Android 10 или новее. Для записи вращения системная анимация
должна быть включена. Если анимация отключена, пропустите запись и укажите
это в отчёте. Не меняйте настройки телефона.

```bash
pkg=app.autplay.qa.musicshare
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s "$device" shell am instrument -w -e secureReturn true \
  -e class app.autplay.ui.SecureReturnDeviceTest "$runner"
adb -s "$device" shell am instrument -w -e ringOrbit true \
  -e class app.autplay.ui.RingOrbitDeviceTest "$runner"
```

[Проверка окон](../../apps/android/src/androidTest/kotlin/app/autplay/ui/SecureReturnDeviceTest.kt)
открывает тестовые формы пароля, QR привязки, восстановления и удаления
в одной Activity. Действия с аккаунтом не отправляются. После закрытия
каждой формы проверьте три снимка Compose в закрытом кеше приложения.
В имени `secure-return-<сценарий>-<экран>.png` сценарий принимает значения
`password`, `qr`, `recovery` или `deletion`, экран — `settings`, `library`
или `player`. Системные скриншоты для этой проверки не требуются.

[Запись вращения](../../apps/android/src/androidTest/kotlin/app/autplay/ui/RingOrbitDeviceTest.kt)
охватывает только область колец. В `cache/ring-orbit.zip` находятся два
15-секундных ряда JPEG и три таблицы CSV со временем копирования,
углом и длительностью отрисовки. Извлеките файлы до удаления QA через
`adb -s "$device" exec-out run-as "$pkg" cat cache/<имя>`, сохраняя
вывод в двоичном режиме. Проверьте неподвижность обложки, полный оборот
за 12 секунд и последовательность кадров в местах наибольших задержек.
Отдельно отметьте опоздания отрисовки. Сравнение режимов использует
синтетические уровни сигнала.

## Две записи из Sona в волне «Спокойствие»

[Тест волны](../../apps/android/src/androidTest/kotlin/app/autplay/playback/VaultMoodDeviceTest.kt)
требует одноразовой Sona с вымышленным пользователем и двумя доступными
записями. Обе должны получить вычисленную метку `calm` без ручной правки.
Проверьте её в снимке и журнале изменений. Поднимите стенд на
`127.0.0.1:18540` с маршрутами синхронизации, выбора варианта,
потокового воспроизведения и управления сеансом. Только на стенде
используйте тестовое значение `Bearer qa-mood`. Локальный обработчик
`GET /fixture` возвращает объект с двумя полями.

- `binding` содержит `user_id`, `device_id`, `server_profile_id` и `journal_epoch`.
- `tracks` содержит два объекта с полями `recording_id`, `audio_variant_id`,
  `user_track_ref_id` и `size` в байтах.

Проверьте, что порт на устройстве свободен. Перенаправление снимается
при выходе из блока. Используйте свежую установку без профилей и базы Room.

```bash
(
  set -e
  adb -s "$device" reverse --no-rebind tcp:18540 tcp:18540
  trap 'adb -s "$device" reverse --remove tcp:18540' EXIT
  adb -s "$device" shell am instrument -w -e vaultMood true \
    -e class app.autplay.playback.VaultMoodDeviceTest "$runner"
)
```

Ожидается `OK (1 test)`. Проверьте на стенде размеры обоих ответов.
Разрешение скачивания в тарифицируемой сети действует в тестовом профиле
с адресами на loopback. Тест сверяет метки в Room и размеры скачанных файлов
в Media3, запускает локальную волну и проверяет продвижение обеих записей
минимум на две секунды с ручным переходом. После прогона проверьте, что
перенаправление отсутствует, удалите тестовую установку и временную Sona.

## Воспроизведение на выделенном телефоне

Для каждой группы ниже установите оба QA APK 1.1.7 (код 56)
через `adb -s "$device" install -t` с путём к каждому APK. Начинайте
с чистой установки без профиля и активной очереди. Если QA-пакеты уже
есть, выберите другое чистое устройство. Сверьте серийный номер, ID пакетов
и SHA-256 APK. Оставьте экран включённым и разблокированным, кроме
согласованного этапа в тесте длинной очереди. Все аудиозаписи
и обложки синтетические. HTTP обслуживает MockWebServer на самом устройстве.
Для онлайн-сценариев Android должен видеть активное подключение. Рабочая
Sona, вход в аккаунт и перенаправление портов не нужны.

Задайте в Bash `device` как серийный номер выделенного телефона. Сохраняйте
вывод каждого запуска и файлы из кеша в отдельный пустой каталог. После
каждой группы удалите только установленную пару QA-пакетов, включая случаи
ошибки. Пропущенный тест не засчитывайте.

```bash
pkg=app.autplay.qa.musicshare
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
suite=app.autplay.playback
```

### Неполный ответ Vault

```bash
adb -s "$device" shell am instrument -w -e class "$suite.VaultPlaybackDataSourceTest" "$runner"
```

[Тест источника](../../apps/android/src/androidTest/kotlin/app/autplay/playback/VaultPlaybackDataSourceTest.kt)
использует подставной HTTP-клиент. Ожидается `OK (5 tests)`. Для неполных
ответов 200 и 206 с известной длиной должна возникать ошибка чтения до
передачи признака конца файла в кеш. Допустимый короткий диапазон в конце
файла должен читаться без ошибки.

### Восстановление связи с Media3

[Четыре теста контроллера](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackControllerRecoveryTest.kt)
проверяют подключение модели плеера к уже работающей службе. Запускайте
в отдельной установке QA с пустой очередью.

```bash
adb -s "$device" shell am instrument -w \
  -e class "$suite.PlaybackControllerRecoveryTest" "$runner"
```

Первое подключение завершается ошибкой. Модель должна подключиться со второй
попытки, обновлять позицию на обеих записях и получить ID следующей записи
после автоматического перехода. Отдельно проверяется отмена ожидающего
повтора при остановке и уничтожении экрана после синхронного отказа и
ошибки асинхронного подключения.

В дополнительном прогоне на Android 11 остановили экран, поставили
воспроизведение на паузу и возобновили его через службу. При возврате
экрана один раз отклонили создание контроллера. До исправления позиция
модели осталась на 322 мс, когда служба дошла до 9 091 мс. После перехода
на вторую запись модель потеряла текущий трек. Ещё один переход экрана
в активное состояние восстановил связь.

Первые пять повторов выполняются с задержками 0,5, 1, 2, 4 и 8 секунд.
Если отказы продолжаются, следующая попытка назначается через восемь
секунд, пока на переднем плане виден плеер с активной очередью. При
остановке экрана ожидание отменяется. Если сама попытка не завершилась
за восемь секунд, модель освобождает ожидающий контроллер и повторяет
подключение. Успешная привязка сбрасывает счётчик. Эти операции не
запускают воспроизведение заново.

Два дополнительных теста моделируют шесть последовательных отказов
и зависание первой попытки. До исправления через 32 и 15 секунд
соответственно экран всё ещё не получил текущую запись. Независимый
контроллер при этом показывал воспроизведение на отметках 30 795
и 14 673 мс. В обоих тестах после восстановления должны двигаться
шкалы на первой и второй записях. Между ними служба переходит
автоматически, экран остаётся активным.

На исправленной сборке вторая попытка состоялась через 525 мс. После
автоматического перехода на вторую запись отметки службы, независимого
контроллера, системной медиасессии и модели экрана составили соответственно
2 167, 2 161, 2 164 и 2 145 мс. Это тест потери подключения. Он не подтверждает
причину исходной жалобы и не проверяет отрисовку системной карточки на Galaxy.

### Длинная очередь на Galaxy

[Проверка](../../apps/android/src/androidTest/kotlin/app/autplay/playback/LongQueueDeviceTest.kt)
запускает 50 различимых тихих тонов. Для прогона с блокировкой заранее
согласуйте действия с владельцем. Добавьте `-e manualLock true` перед
`-e class` и следите за `phase` из второго терминала с теми же переменными.
При `lock` на записи 17 владелец выключает экран боковой кнопкой и ждёт.
При `unlock` на записи 18 он разблокирует телефон и оставляет QA на экране.
Каждое действие нужно выполнить в течение 90 секунд. Без этого аргумента
оставьте экран разблокированным на всём протяжении проверки.

```bash
adb -s "$device" shell am instrument -w -e longQueue true \
  -e class "$suite.LongQueueDeviceTest" "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/long-queue.json > long-queue.json
```

Для проверки паузы при действующем разрешении на воспроизведение
добавьте перед `-e class` параметр `-e verifyOnlineResume true`.
Нужен доступный сетевой интерфейс. Разрешение выдаёт тестовая Sona
на локальном сервере внутри QA. На шестой записи проверяются короткая
пауза и движение всех трёх позиций после возобновления. В
`leaseBeforePause` и `leaseAfterResume` должны совпасть счётчики
`qaGrants` и `qaReleases`. На двадцатой записи плеер успевает
освободить разрешение. Повторная пауза не должна запускать звук.
Затем тест задерживает следующий ответ и отменяет запуск.
Проверьте `repeatedPause`, `cancelledGrant` и `afterReacquire`.
Звук должен возобновиться только по следующей команде воспроизведения.
Все команды в этой проверке выполняет тест.

Во втором терминале можно опрашивать состояние раз в секунду с помощью `jq`.

```bash
for ((i=0; i<560; i++)); do
  phase=$(adb -s "$device" exec-out run-as "$pkg" cat cache/long-queue.json 2>/dev/null |
    jq -r '.phase' 2>/dev/null)
  case "$phase" in
    lock|unlock) echo "$phase" ;;
    done|failed) break ;;
  esac
  sleep 1
done
```

Проверьте `OK (1 test)`, `phase=done`, 50 строк и 49 переходов Media3.
В журнале индексы начинаются с нуля. Должно быть
25 ручных переходов (`SEEK`) и 24 автоматических (`AUTO`), ускоренных
перемоткой за 450 мс до конца. В каждой строке сверьте название, подпись
обложки и прирост шкалы на 250 мс или больше в `mini` и `full`. Цвет
проверяется в системной медиасессии. Позиции сервиса, контроллера и
системной медиасессии должны расти с расхождением от сервиса до секунды.
Проверьте остановку на паузе, переходы при остановленной Activity и
поля `lockedAt`, `advancedLockedAt`, `resumedAt` при физической блокировке.

Сверьте `beforeNotification`, `miniNotification` и `fullNotification` для
каждой записи. Признаки `present`, `title` и `artist` должны быть истинны.
Тест запрашивает у NotificationManager только уведомления своей QA и выбирает
карточку по токену сессии. Название и исполнитель меняются на каждом переходе.
Для возврата из фона, паузы и блокировки есть отдельные замеры. На обновление
уведомления отводится до четырёх секунд. Чтобы проверить отрисовку системной
шторки на конкретном устройстве, нужен отдельный осмотр.

На отдельном эмуляторе Android 11 добавьте `-e verifyShade true` к
параметрам длинной очереди. Во время переходов 12 → 13 и 31 → 32
тест раскрывает системную шторку. Сначала запись меняется автоматически,
затем в другом участке очереди по команде. До и после каждой смены
проверяются название и исполнитель в видимых элементах SystemUI.
Поля `shadeBefore` и `shadeAfter` должны содержать `title=true`,
`artist=true` и `stale=false`. После смены старая подпись должна исчезнуть.
В `shade` сверяются три позиции и данные медиасессии. В `shadeAudio`
проверяется полоса звукового сигнала новой записи. После закрытия
шторки окно QA должно вернуть фокус, время сохраняется в `shadeReturnedAt`.
На Galaxy A55 (SM-A556E, API 37) и M52 (SM-M526B, API 33) после
согласования с владельцем используйте отдельный аргумент `-e verifyGalaxyShade true` вместо
`-e verifyShade true`. В этом варианте тест ищет только заданные
подписи QA в системных окнах. На A55 первой открывается панель быстрых
настроек, на M52 — уведомления. Если подписи не найдены, тест закрывает
первую панель и открывает вторую. В `shadeBeforeProbes` и `shadeAfterProbes`
видно, вернул ли поиск совпадения. Отсутствие совпадений само по себе
не доказывает, что карточка не отображалась. Тест не меняет переключатели
и не делает снимков.
В мини-плеере сверяются текст и описание обложки, без измерения
пикселей шкалы. В полном плеере проверяется движение ползунка.
Проверку с блокировкой запускайте отдельно.

При переходе ожидающий плеер может ещё показывать предыдущую запись.
Сопоставьте `firstMismatch` и `during` со временем события Media3,
`firstRecoveryMs` и последующим продвижением всех трёх позиций.
Для уведомления смотрите `firstNotificationMismatch`, `notificationDuring`
и `waitMs` итогового замера. Сохраните и случаи без восстановления.

На восьмой записи локальный сервер обрывает ответ после 64 044 байт.
Проверьте в `stream` ожидание данных около четвёртой секунды, последний
запрос с `bytes=64044-` и продолжение той же записи. До обрыва возможен
отдельный запрос на чтение после предварительной загрузки. При ошибке
сохраните JSON до удаления пакетов. Сопоставьте `firstFailure` и последнюю
строку с событиями `events`, причиной перехода и заполнением буфера.

### «Моя волна» после 90 минут одного исполнителя

На чистой QA запустите [проверку истории](../../apps/android/src/androidTest/kotlin/app/autplay/application/recommendation/RecentArtistRunDeviceTest.kt).

```bash
adb -s "$device" shell am instrument -w \
  -e class app.autplay.application.recommendation.RecentArtistRunDeviceTest "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/recent-artist-run.json > recent-artist-run.json
```

Проверьте `OK (1 test)`. В двух временных базах заданы 40 кандидатов и
по 30 прослушиваний по три минуты. Сравнение использует расчётные даты.
Для 90 минут подряд ожидаются `first20Counts` со значениями 0, 2, 4, 4
на отметках 0, 60, 120 и 1440 минут. Для двух дней ожидается по 4.
В обоих случаях у любимой записи остаётся место 10, в маленькой медиатеке
доступны все восемь записей, порядок другой волны сохраняется.

### Запуск из карточки исполнителя

На новой чистой QA проверьте кнопку воспроизведения, порядок песен,
переход с главной обратно в карточку, сохранение лайка и возврат
в «Мою волну». Используйте закрытые файлы тестового приложения.

```bash
adb -s "$device" shell am instrument -w -e privateSamples true \
  -e class 'app.autplay.OfflineLibraryScreenTest#artistHeroPlaysRankedDiscographyAndNamesTheQueueOnHome' "$runner"
```

Ожидается `OK (1 test)`. Этот сценарий проверяет сам запуск и возврат,
а длительная история моделируется в предыдущей проверке.

### Массовое добавление дискографии

Запустите [сравнение двух копий медиатеки](../../apps/android/src/androidTest/kotlin/app/autplay/playback/DiscographyDeviceTest.kt)
на чистой QA с разрешённым звуком.

```bash
adb -s "$device" shell am instrument -w -e discography true \
  -e class "$suite.DiscographyDeviceTest" "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/discography.json > discography.json
```

Должны пройти три пары по 20 стартов на каждую копию, всего 120 на телефон.
Тест запрашивает обычную локальную волну после импорта в Room. Сравните
`roomCandidates`, `selected`, `first20`, `started` и `samples` для базовой
коллекции из 50 записей и расширенной из 200. Проверьте одинаковые лайки
и прослушивания, совпадение ID в плеере и истории, движение позиции
и соответствие диапазона частот по данным PCM. После короткого начала каждой записи
контроллер переходит к следующей. Это измерение числа фактических стартов.
Файлы находятся в закрытом кеше, разрешения на общую медиатеку не требуются.

### Первый запуск волны после обновления с 1.1.6

Понадобятся две сборки, каждая с тестовым APK. В чистую копию всего
тега `v1.1.6` добавьте только [тест подготовки](../../scripts/qa/wave_upgrade/WaveUpgradeSeedDeviceTest.kt)
в каталог `apps/android/src/androidTest/kotlin/app/autplay/`. Сохраните
в копии `server/src/autplay/domain/labels`. Эти файлы входят в приложение.
Соберите обе версии последовательно из соответствующих корней с одной
отладочной подписью.

```bash
./gradlew --offline --no-daemon --max-workers=1 --dependency-verification=strict \
  -Pautplay.qaSideBySide=true -Pautplay.qaAppLinksHost=qa.autplay.invalid \
  :apps:android:assembleDebug :apps:android:assembleDebugAndroidTest
```

Задайте в Bash `old` и `new` как абсолютные пути к соответствующим
`apps/android/build/outputs/apk`. Проверьте у обеих сборок ID пакета
`app.autplay.qa.musicshare`, ID тестов с суффиксом `.test`, подписи,
версии 55 и 56, SHA-256 и отсутствие обоих пакетов на телефоне.
Выполняйте команды по шагам и останавливайтесь при любой ошибке.

```bash
adb -s "$device" install -t "$old/debug/android-debug.apk"
adb -s "$device" install -t "$old/androidTest/debug/android-debug-androidTest.apk"
adb -s "$device" shell am instrument -w -e waveUpgrade seed \
  -e class 'app.autplay.WaveUpgradeSeedDeviceTest#seed' "$runner"
adb -s "$device" exec-out run-as "$pkg" cat files/wave-seed.json > seed.json
```

Ожидается `OK (1 test)`. Проверьте схему 24, 101 запись, два события
прослушивания и 104 события журнала. Обновите оба QA APK поверх старых.
Данные приложения и кеш должны сохраниться.

```bash
adb -s "$device" install -r -t "$new/debug/android-debug.apk"
adb -s "$device" install -r -t "$new/androidTest/debug/android-debug-androidTest.apk"
```

Перейдите в каталог `server` версии 1.1.7. В окружении тестов Sona укажите
новый абсолютный путь `evidence` для протокола. В отдельном терминале
запустите [локальный стенд](../../scripts/qa/wave_upgrade/sona.py).

```bash
python -I -B ../scripts/qa/wave_upgrade/sona.py "$evidence"
```

После появления `ready.json` убедитесь, что порт 18761 свободен для
перенаправления на телефоне. Используйте `name` для разных написаний имени.
Второй прогон с `catalog` для разных подписей одного каталожного ID начните
с чистой QA 1.1.6 и повторите весь сценарий в новом каталоге протокола.

```bash
adb -s "$device" reverse --no-rebind tcp:18761 tcp:18761
adb -s "$device" shell am instrument -w -e waveUpgrade name \
  -e class app.autplay.application.recommendation.WaveUpgradeDeviceTest "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/wave-upgrade.json > wave-upgrade.json
```

После каждого прогона, включая сбои, создайте файл `stop` в каталоге
стенда. Снимите только созданное вами перенаправление командой
`adb -s "$device" reverse --remove tcp:18761`. Проверьте ID и хеши
установленных QA-пакетов, удалите их и убедитесь в отсутствии остатков.

[Тест обновления](../../apps/android/src/androidTest/kotlin/app/autplay/application/recommendation/WaveUpgradeDeviceTest.kt)
проверяет переход на схему 28, сохранение истории, лайка и журнала.
Сверьте `server.json` и `wave-upgrade.json` по ID запроса и порядку записей.
В режиме подготовки выдача сохраняется в памяти до старта. Для офлайн-пакета
и локального подбора пополнение выполняет сам телефон. Проверьте отсутствие
дублей, недавних повторов и серий Joji внутри порций и на каждом стыке.
Стенд запускает ранжирование Sona v5 и HTTP API на подготовленном снимке.
Проверка не требует аккаунта пользователя или рабочего сервера.

### Обновление с историей и активной волной

Используйте отдельную установку QA с теми же ID пакета и подписью на обеих версиях.
Подготовьте версию 55 по инструкции выше, добавив в её androidTest
[HistorySeedDeviceTest](../../scripts/qa/wave_upgrade/HistorySeedDeviceTest.kt).
Установите её и тестовый APK на чистое устройство для проверки. Убедитесь,
что до установки там нет ни одного пакета с этими ID. Основной AutPlay
и его данные для этой проверки не нужны.

Файл `history-input.json` содержит массив `rows`. В каждой строке по порядку
идут номер трека от 1 до 101, давность старта в миллисекундах, прослушанное
время и длительность в миллисекундах, доля прослушивания, источник и контекст.
Длительность и доля могут быть `null`. Достаточно 101 события от старых к новым,
с разным временем старта. Для воспроизводимой проверки без сервера создайте
синтетический файл. Все примеры ниже рассчитаны на Bash.

```bash
python -c 'import json; print(json.dumps({"rows":[[1+i%92,(102-i)*200000,90000,180000,0.5,"WAVE","GENERAL"] for i in range(101)]}))' > history-input.json
pkg=app.autplay.qa.musicshare
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s "$device" shell run-as "$pkg" mkdir -p cache
adb -s "$device" shell -T run-as "$pkg" dd of=cache/history-input.json < history-input.json
adb -s "$device" shell am instrument -w -e historyUpgrade seed \
  -e class 'app.autplay.HistorySeedDeviceTest#seed' "$runner"
adb -s "$device" install -r -t "$app56"
adb -s "$device" install -r -t "$tests56"
adb -s "$device" shell am instrument -w -e historyUpgrade verify \
  -e class 'app.autplay.HistoryUpgradeDeviceTest#verify' "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/history-verify.json
```

Ожидайте `OK (1 test)` на каждом этапе. [Проверка 56](../../apps/android/src/androidTest/kotlin/app/autplay/HistoryUpgradeDeviceTest.kt)
сверяет 100 видимых событий и 101 переносимое событие, время прослушивания,
состояние синхронизации и отсутствие выдуманных причин пропуска.
У тестовой волны «Для бега» сохраняются три позиции и смещение 5 432 мс.
Без сети добавляется четвёртая запись, контрольная запись с другим настроением
остаётся за пределами очереди. Итоговая фаза — `done`.

### Добровольная сверка очереди и истории при обновлении

Сверка рассчитана на первый переход локальной базы Room 24 → 28.
При обычном запуске она выключена. Согласие на одном телефоне
не включает её на втором. В QA используйте только вымышленные профили.
Работа с установленным `app.autplay` требует согласованного обновления
с прежней подписью и проверенного способа восстановления.

1. До обновления оставьте старую личную волну на паузе. Отметьте для себя
   позицию, режим повтора и соседей. Названия и снимки экрана для протокола
   не нужны. Сохраните данные приложения при установке обновления.
2. Убедитесь, что согласован штатный обмен с нужной Sona. Диагностика
   не отправляет отчёт или содержимое профиля. При запуске приложения
   продолжает работать обычная синхронизация аккаунта.
3. После установки проверенного подписанного обновления первым запуском
   откройте запрос на выбранном устройстве. Вместо `SERIAL` подставьте его
   локальный идентификатор. Не записывайте его в отчёт.

   ```text
   adb -s SERIAL shell am start -n app.autplay/.MainActivity -a app.autplay.action.REQUEST_UPGRADE_CHECK
   ```

4. Пока виден запрос, не открывайте ссылки AutPlay. Входящая ссылка может
   остаться без обработки. Владелец выбирает «Проверить и открыть» либо
   «Отмена». При отказе проверка
   не начинается. Если Android уже запустил службу или фоновое задание, база
   могла открыться раньше. Если исходное состояние недоступно, зафиксируйте
   этот результат. Не очищайте данные и не устанавливайте старый APK.
5. Откройте настройки и раздел диагностики. Первые три строки относятся
   к миграции, очереди с позицией и истории. Дождитесь окончания двух
   полных обменов, оставив очередь и позицию без изменений. Проверьте
   четвёртую и пятую строки. Задания с продолжением обмена недостаточно.
   Без поддержки `wave_activity` на Sona сверка после обмена не подтверждается.
   Совпадение состояний истории дважды не доказывает повторную доставку
   одной и той же страницы.
6. После этих проверок можно продолжить слушать волну. При выключенном
   повторе штатное пополнение происходит у конца очереди. В шестой строке
   проверяется сохранность исходного порядка, отсутствие дублей и неизменность
   активной записи и позиции внутри операции добавления. Если добавления
   не было, статус может остаться в ожидании. Отдельно проверьте слышимое
   продолжение волны.
7. Зафиксируйте только исход каждого шага и модель телефона. «Нет данных»,
   «ожидание» и «не удалось подтвердить» не дают основания принимать
   соответствующий пункт. Неопределённый результат может означать изменение
   очереди, превышение бюджета проверки или неполный обмен.

Сравнение использует одноразовый ключ и контрольные значения в памяти.
Результаты можно удалить кнопкой «Остановить и удалить результаты».
Они также исчезают при смене привязки после исходной сверки, при завершении
процесса и через 15 минут. Сбой чтения в проверке не отменяет штатную
миграцию. Ошибка самой миграции прерывает её.

### Трек, альбом и дискография в Vault

Для [теста кнопок](../../apps/android/src/androidTest/kotlin/app/autplay/FoksinVaultDeviceTest.kt)
понадобятся чистая QA 56, видимый экран и доступная сеть для WorkManager.
Сервер в тесте слушает только адрес 127.0.0.1 на телефоне. Сеть и громкость
устройства тест не меняет.

```bash
adb -s "$device" shell run-as "$pkg" mkdir -p cache
printf '%s' '{"artist":"QA Artist","album":"Album A","track":"Track 1","albumTracks":4,"discographyTracks":7}' |
  adb -s "$device" shell -T run-as "$pkg" dd of=cache/foksin-input.json
adb -s "$device" shell am instrument -w -e foksinVault true \
  -e class 'app.autplay.FoksinVaultDeviceTest#vaultOnly' "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/foksin-vault.json
```

Ожидайте `complete`, восемь действий в двух профилях, отсутствие заданий на
скачивание в телефон и повтор после неполной выдачи. Здесь сервер имитирует
прогресс. После каждого сценария сверьте хеши установленных пакетов
и удалите обе временные установки, включая их закрытый кеш.

[Серверная проверка](../../server/tests/postgresql/test_foksin_vault.py)
выполняется в составе тестов PostgreSQL на одноразовой базе проекта.
В ней работают очередь заданий и файловое хранилище. Аудио создаётся в тесте.
Каждый вариант запускается на пустом Vault и повторяется. Отдельная цепочка
проверяет повторное использование трека в альбоме и альбома в дискографии.
Для сверки используются хеши, два диапазона чтения, состояние записей
и число новых объектов. По умолчанию тест автономный. Переменная
`AUTPLAY_QA_CATALOG_FIXTURE` может задавать путь к локальному файлу формата
`{"artist":"QA","releases":[{"album":"A","tracks":["X","Y"]},{"album":"B","tracks":["Y","Z"]}]}`.
В этой фикстуре одинаковые названия обозначают одну и ту же запись.
Отдельные версии с одинаковыми названиями для такого сравнения не подходят.

### Поиск исполнителя в Яндекс Музыке

В Android выберите поиск по исполнителям. Если среди результатов MusicBrainz
нет точного совпадения, нажмите «Искать в Яндекс Музыке». Только после нажатия
Sona отправляет имя в публичный поиск Яндекса. На первой странице треков
Sona выбирает до десяти исполнителей с совпавшим именем и до трёх примеров
для каждого. Сверьте песни у тёзок. Если нужного артиста нет на этой странице,
можно вставить его ссылку в «Импорт по ссылке», например
[ФОКСИН](https://music.yandex.ru/artist/25240370).

Sona должна поддерживать эту функцию. В разделе `[api]` включите
`internet_music_enabled` на тестовом сервере. Параметр `yandex_artist_lookup`
по умолчанию включён и действует только вместе с интернет-музыкой.
Значение `false` или переменная `AUTPLAY_YANDEX_ARTIST_LOOKUP=0` отключает
поиск и импорт исполнителей. Существующие ссылки на альбомы и плейлисты
не зависят от этого переключателя.

Выбор открывает форму импорта. Просмотр показывает треки из каталога
исполнителя, включая совместные записи. Для одного импорта доступно
до 840 позиций. Если список слишком велик, используйте ссылки на альбомы.
Проверьте состав до сохранения. Только подтверждение создаёт личный плейлист
и запускает поиск доступных записей для Vault. Ссылка не даёт доступа к аудио
Яндекса. Если источник указал отдельную версию, например Live, для неё
требуется точное совпадение. Студийная запись с тем же названием не подходит.

[Два теста Android](../../apps/android/src/androidTest/kotlin/app/autplay/ui/YandexArtistLookupTest.kt)
работают только в изолированной QA. Они используют временные настройки
профиля и локальные HTTP-ответы. Ожидается `OK (2 tests)`.

```bash
adb -s "$device" shell am instrument -w -e yandexArtist true \
  -e class app.autplay.ui.YandexArtistLookupTest "$runner"
```

Первый тест проверяет явный запрос, ответ старого сервера, повтор,
выбор одного из двух тёзок и предпросмотр без подтверждения. Второй
отбрасывает запоздалый результат после смены аккаунта.
[Проверки PostgreSQL](../../server/tests/postgresql/test_yandex_artist_import.py)
отдельно проверяют сохранение, повтор, разделение пользователей и версии треков.

### Поиск и обновление метаданных

```bash
adb -s "$device" shell am instrument -w -e class "$suite.PlaybackPendingSearchTest" "$runner"
adb -s "$device" shell am instrument -w -e class "$suite.PlaybackPendingMetadataTest" "$runner"
```

Для [поиска](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackPendingSearchTest.kt)
ожидается `OK (2 tests)`, для [метаданных](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackPendingMetadataTest.kt)
ожидается `OK (1 test)`. В обоих случаях ответы HTTP 200 и 503 задерживаются
до ручной или автоматической смены трека. Автоматический переход ускоряет
перемотка за 500 мс до конца. Проверьте успешный следующий запрос и переход.
ID и название должны совпадать в сервисе, модели интерфейса, Media3 и системной
медиасессии. Позиции в последних трёх должны продвинуться минимум на 250 мс
с отклонением от Media3 до секунды. Цвет обложки сравнивается по источнику
интерфейса в Room и изображениям в Media3 и системной медиасессии.

### Свайп и перезапуск процесса

[Тест восстановления](../../apps/android/src/androidTest/kotlin/app/autplay/playback/WaveSwipeRecoveryDeviceTest.kt)
сам смахивает мини-плеер влево. Первая стадия ждёт остановки процесса 14 секунд
после записи контрольной точки. Запустите весь блок сразу, для чтения JSON
нужен `jq`. Между стадиями сохраните установку и данные QA.

```bash
(
  set -e
  caseName="$suite.WaveSwipeRecoveryDeviceTest"
  adb -s "$device" shell am instrument -w -e waveRecovery seed \
    -e class "$caseName#swipeAndHoldUnfinishedListen" "$runner" > wave-seed.log 2>&1 &
  seed=$!
  for ((i=0; i<75; i++)); do
    if adb -s "$device" exec-out run-as "$pkg" cat cache/wave-recovery.json > wave-seed.json 2>/dev/null &&
       jq -e '.pending and .swipe == "MANUAL_NEXT" and .position >= 2000' wave-seed.json >/dev/null; then
      break
    fi
    sleep 1
  done
  test "$i" -lt 75
  test "$(adb -s "$device" shell pidof "$pkg" | tr -d '\r')" = "$(jq -r .pid wave-seed.json)"
  adb -s "$device" shell am force-stop "$pkg"
  wait "$seed" || true
  test -z "$(adb -s "$device" shell pidof "$pkg")"
  adb -s "$device" shell am instrument -w -e waveRecovery restore \
    -e class "$caseName#recoverOnceAndFinish" "$runner"
  adb -s "$device" exec-out run-as "$pkg" cat cache/wave-recovery.json > wave-restore.json
  jq -e --slurpfile seed wave-seed.json '.newProcess and .pending == false and
    .first == $seed[0].first and .second == $seed[0].second and
    .rows == 2 and .final == "EXIT"' wave-restore.json
)
```

Прерывание `seed` ожидаемо. Для `restore` требуются `OK (1 test)` и результат
`true` у `jq`. В истории должны остаться два прослушивания с прежними ID,
первое с причиной `MANUAL_NEXT`, второе с `EXIT`.

### Приоритет авторизации Vault

```bash
adb -s "$device" shell am instrument -w -e class "$suite.PlaybackAuthorizationPriorityTest" "$runner"
```

[Тест](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackAuthorizationPriorityTest.kt)
задерживает разрешение на воспроизведение и первые байты звука. Запрос
обложки должен дождаться обоих событий. Ожидается `OK (1 test)`.

### Обложка при ограниченной скорости

```bash
adb -s "$device" shell am instrument -w -e artworkBudget true \
  -e class "$suite.PlaybackArtworkBudgetTest#compareArtworkUnderBandwidthLimit" "$runner"
adb -s "$device" exec-out run-as "$pkg" cat cache/artwork-budget.json > artwork-budget.json
jq -e '.jpegBytes as $size | .jpegSha256 as $hash |
  .complete and [.runs[].artwork] == [false,true,true,false] and
  all(.runs[]; .measured and .metadataRequests == 2 and
    (if .artwork then
      (.jpegAttempts | length) == 2 and .jpegCompleted == 1 and
      .jpegAbortedBytes > 0 and .jpegAbortedBytes < $size and
      .jpegAttempts[1].seekAudioBytes >= 80000 and
      .jpegAttempts[1].requestMs >= .reserveRestoredMs and
      .jpegAttempts[1].requestMs >= .seekProgressMs and
      .jpegAttempts[1].bytes == $size and .decodedSha256 == $hash
    else (.jpegAttempts | length) == 0 end))' artwork-budget.json
```

Для [сравнения](../../apps/android/src/androidTest/kotlin/app/autplay/playback/PlaybackArtworkBudgetTest.kt)
нужны `OK (1 test)` и `true`. Четыре прогона используют общий для WAV и JPEG
лимит 40 960 байт/с. В порядке ABBA режим A использует локальную миниатюру,
режим B дополнительно загружает JPEG. В каждом B ожидаются два полных GET
без Range. Перемотка на 26-ю секунду прерывает первый ответ во время передачи.
Повтор с начала допустим только после возобновления воспроизведения и
накопления пяти секунд звука (80 000 байт). Проверьте размер и SHA-256
завершённого JPEG, декодирование в 500 × 500 и отсутствие третьего запроса.

Сравните задержку первого сигнала
(`firstPcmMs - releaseFirstByteMs`), паузы, возобновление после перемотки
и переход к следующему треку. Первый сигнал фиксируется по 100-миллисекундному
окну PCM на выходе плеера. Слышимость, отсутствие обрывов в физической
гарнитуре и работу её кнопок проверяйте отдельно.

### Физическая кнопка гарнитуры

Для [проверки «Далее»](../../apps/android/src/androidTest/kotlin/app/autplay/playback/WaveHeadsetDeviceTest.kt)
нужны телефон с Android 13 или новее и физическая Bluetooth-гарнитура с
медиакнопкой. Выберите её для воспроизведения. Запустите команду в первом
терминале. Тест воспроизводит тихие синтетические ноты без изменения громкости.

```bash
adb -s "$device" shell am instrument -w -e waveHeadset true \
  -e class "$suite.WaveHeadsetDeviceTest#physicalNextEndsOnlyTheFirstWaveListen" "$runner"
```

Во втором терминале задайте те же `device` и `pkg`. Читайте маркер, пока
не появится `stage=ready` с `route=bluetooth`. После сигнала в течение
110 секунд один раз подайте команду «Далее» кнопкой гарнитуры. Не используйте
экранные кнопки, ADB или эмуляцию клавиш для переключения.

```bash
adb -s "$device" exec-out run-as "$pkg" cat cache/wave-headset.json | jq .
```

После `OK (1 test)` прочитайте маркер ещё раз. Ожидаются `stage=done`,
`done=true`, `manualNext=1`, `rows=2` и разные ID у `first` и `second`.
Первое прослушивание завершается с `MANUAL_NEXT`, второе — с `EXIT` после
остановки тестом. Отдельно запишите, слышна ли смена нот в гарнитуре.
Маркер подтверждает выбор маршрута Android и переход, источник нажатия
подтверждает слушатель. Если гарнитура переключает трек двойным нажатием
Play, нажмите дважды в рамках одной команды.

### Возврат из тематической волны на слух

На отдельной чистой QA-установке слушатель только слушает.
[Тест](../../apps/android/src/androidTest/kotlin/app/autplay/OfflineLibraryScreenTest.kt)
нажимает «×» в волне «Перед сном» после пустой выдачи и повторной попытки,
затем в роке, пока сервер удерживает ответ пополнения.

```bash
for method in emptyOfflineWaveKeepsThePlayingTrackAndAllowsRetry closingRockDuringRefillPlaysOnlyTheNewWavesContinuation
do
  adb -s "$device" shell am instrument -w -e privateSamples true -e waveListening true \
    -e class "app.autplay.OfflineLibraryScreenTest#$method" "$runner"
  adb -s "$device" exec-out run-as "$pkg" cat cache/wave-listening.json | jq .
  adb -s "$device" exec-out run-as "$pkg" cat cache/wave-output.json | jq .
done
```

В каждом случае ожидаются `OK (1 test)` и три разные частоты новой очереди
после исходных 220 Гц. Дайте слушателю отдельно описать обе серии.
В `wave-output.json` ожидаются четыре ненулевых окна PCM. В исходной волне
преобладает полоса ниже 250 Гц. В трёх новых записях преобладает полоса
выше 250 Гц. Поле `sourceHz` задаёт частоту исходного файла. Индикатор
плеера измеряет энергию по полосам. Микрофон не используется.
Сопоставьте частоты с тем, что слушатель услышал после выхода, ручного перехода
и автоматической смены трека. В роке новая очередь должна получить ещё
четыре записи, запоздалый ответ старой волны не должен менять её состав.
