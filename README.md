<p align="center"><img src="assets/readme/autplay-logo.svg" width="72" height="72" alt="Логотип AutPlay"></p>
<h1 align="center">AutPlay</h1>

<p align="center"><strong>Музыкальная библиотека и плеер для Android и Mac</strong></p>

Добавьте свои аудиофайлы и слушайте их офлайн. Включите **«Мою волну»**, чтобы заново открыть музыку из коллекции. С личным сервером **Sona** можно переносить плейлисты, искать издания альбомов и слушать вместе на Android.

**[Скачать AutPlay для Android и сервер Sona][downloads]** · [Mac Community 1.1.4][mac-download] · [Что нового в 1.1.6][notes]

Исходный код AutPlay для [1.1.6][source-116], [1.1.5][source-115] и [1.1.4][source-114]. В этих версиях Sona используются FFmpeg и ffprobe 8.1.2 (GPLv3 или более поздняя версия). [Исходники FFmpeg и ffprobe][ffmpeg-source] · [Рецепт сборки FFmpeg со ссылками на исходники библиотек][ffmpeg-build].

Android 8.0 и новее · Mac с Apple Silicon и macOS 13 и новее · Sona для Linux x86-64.

<p align="center">
  <a href="assets/readme/android-1.1.6-home.png"><img src="assets/readme/android-1.1.6-home.png" width="250" alt="Главная и кольца воспроизведения"></a>
  <a href="assets/readme/android-1.1.6-library.png"><img src="assets/readme/android-1.1.6-library.png" width="250" alt="Моя музыка с плитками треков, альбомов и плейлистов"></a>
  <a href="assets/readme/android-1.1.6-artists.png"><img src="assets/readme/android-1.1.6-artists.png" width="250" alt="Топ месяца и понравившиеся исполнители с портретами"></a>
</p>

**Android 1.1.6.** Главная на Galaxy M52, «Моя музыка» и «Любимые исполнители» на эмуляторе с демонстрационной медиатекой. Нажмите на снимок, чтобы рассмотреть экран. [Авторы и лицензии портретов](assets/readme/PHOTO_CREDITS_1.1.6.md).

## Что нового в 1.1.6

- **Моя музыка.** Одно поле ищет треки в медиатеке и интернете. Заголовок «Мне нравится» открывает коллекцию, а «Любимые исполнители» — ваш топ месяца и артистов, которым вы поставили лайк.
- **Плеер.** После перемотки и свайпа главная, мини-плеер и «Сейчас играет» показывают текущий трек. Кольца реагируют на его звук.
- **Совместное прослушивание.** Комната открывается из нижней навигации. В ней можно показать фото профиля другим участникам с аккаунтом и в любой момент скрыть его.
- **Настройки.** Нажмите значок профиля слева вверху, чтобы изменить фото или открыть загрузки.

## Возможности

<a id="start"></a>

### Библиотека и плеер

- **Локальная музыка.** На Android откройте **Моя музыка → + → Добавить локальный трек**. На Mac выберите **Добавить музыку** или перетащите файлы и папки в библиотеку. Mac сохраняет оригиналы и создаёт копии для плеера.
- **Волна по коллекции на Android.** В «Моей музыке» откройте **«Мне нравится»** и нажмите **«Моя волна по коллекции»**, чтобы собрать очередь из избранных треков.
- **Очередь и управление.** Доступны очередь, повтор, перемешивание и таймер сна. На Android можно перемотать трек прямо с главной, оценить его в уведомлении и вернуться к сохранённой позиции после перезапуска.
- **Моя волна.** Выбирайте настроение, отмечайте любимые записи и пропускайте неподходящие. На главной Android карточка волны показывает кнопку воспроизведения на паузе, а во время прослушивания — обложку, исполнителя и полосу перемотки. Очередь пополняется по ходу прослушивания и чередует исполнителей, когда доступны подходящие треки. На Mac доступна локальная волна, а подключённый аккаунт может получать подборки Sona.
- **Личная медиатека.** Ищите треки, альбомы и исполнителей, собирайте плейлисты, просматривайте историю. На Android доступны редактирование метаданных и обложек, статистика прослушиваний, настройки звука, светлая и тёмная темы.
- **Перенос плейлистов.** Файл `.autplaylist` сохраняет порядок записей между Android и Mac. Перед добавлением можно проверить состав. Для воспроизведения получателю нужен доступ к самим трекам.

<a id="server"></a>

### Каталог, импорт и офлайн-загрузки с Sona

- **Исполнители и релизы.** Из карточки артиста можно перейти к дискографии и совместным записям. «Новинки для вас» показывает релизы знакомых исполнителей.
- **Трек-листы альбомов.** Откройте издание, чтобы посмотреть диски, порядок треков и доступность записей в вашем Vault. При нескольких совпадениях можно выбрать издание MusicBrainz или Discogs.
- **Импорт по ссылке.** Поддерживаются Яндекс Музыка, Spotify и SoundCloud. Перед сохранением видны состав коллекции и доступные записи. Для каждого источника действуют свои условия доступа. [Возможности источников][import]
- **Загрузки с Sona.** На Android выберите «Только в Vault» или «В Vault и на телефон». Для коллекций виден ход загрузки и примерное время ожидания. Загрузку дискографии можно приостановить, продолжить или отменить. Уже сохранённые записи остаются в Vault.
- **Хранилище Vault.** Sona выдаёт доступные аккаунту аудиофайлы и потоки. Владелец сервера может управлять заданиями и обновлять отображаемые названия через Web Admin. Music Preservation Watcher проверяет отслеживаемые релизы по расписанию. [Хранилище и источники][vault]

<a id="account"></a>

### Аккаунт и совместное прослушивание

- **Один аккаунт на разных устройствах.** Синхронизируйте историю, предпочтения и плейлисты. При первом подключении можно перенести любимые треки и выбрать исполнителей для стартовой волны. На Android доступны привязка телефона по QR и восстановление доступа с помощью сохранённого файла или кода. [Подключение и восстановление][accounts]
- **Друзья и приватность на Android.** Находите друзей по публичному ID, управляйте запросами, приглашениями и видимостью статистики.
- **Личная волна друга на Android.** Откройте **Профиль → Друзья → Личная волна**. Здесь можно поделиться своей волной или запросить доступ к волне друга. Ссылка действует семь дней и доступна выбранному другу на том же сервере Sona. Подборка строится из записей, доступных получателю, а его прослушивания по умолчанию не меняют его профиль вкуса.
- <a id="rooms"></a>**Комнаты на Android.** Ведущий собирает общую очередь и управляет воспроизведением на группе до восьми устройств. Можно пригласить гостя или вернуться в комнату после обрыва связи. Каждому участнику нужен доступ к выбранной записи. [Как работают комнаты][rooms]

## В планах

| Направление | Что предстоит сделать |
| --- | --- |
| Совместное прослушивание на Mac | Подключить Mac к комнатам и проверить на устройствах синхронный старт, паузу и восстановление связи с Android. [План Mac Community][mac-plan] |
| Рекомендации Sona | Подготовить следующий этап обучения на реальных показах, завершённых прослушиваниях и признаках аудиозаписей. [Состояние системы рекомендаций][sona-model] |

<a id="developers"></a>

## Разработчикам

[План и результаты проверок AutPlay 1.1.6][dev-notes]

| Компонент | Технологии и точки входа |
| --- | --- |
| Android | Kotlin, Jetpack Compose, Media3, Room и WorkManager. [Приложение](apps/android) · [Воспроизведение](docs/development/PLAYBACK_TRANSITIONS.md) |
| Mac Community | Kotlin, Compose Desktop и AVFoundation. [Клиент](apps/desktop) · [Общие модули](shared) · [Сборка и подпись](docs/operations/MACOS_COMMUNITY.md) |
| Sona | Python, PostgreSQL и файловое хранилище Vault. [Сервер](server) · [Контракты API](contracts/openapi/v1) · [Фоновые обработчики](docs/operations/METADATA_WORKER.md) |
| Обработка музыки | [Поиск и получение записей](tools/local_music_acquisition) · [Вычисления и обучение](gpu) |

Из корня репозитория на Windows можно собрать QA-версию Android и запустить модульные тесты. Она устанавливается рядом с обычным приложением.

```powershell
.\scripts\bootstrap.ps1
.\gradlew.bat --max-workers=1 --dependency-verification=strict -Pautplay.qaSideBySide=true :apps:android:assembleDebug
.\gradlew.bat --max-workers=1 --dependency-verification=strict :apps:android:testDebugUnitTest
```

Для серверных проверок на Linux выполните `bash scripts/bootstrap.sh --server-only`, затем `bash scripts/check.sh --server-only`. Для нативных проверок на Mac используйте `bash scripts/check-desktop.sh`.

[Настройка окружения](docs/operations/FULL_PROJECT_SETUP.md) · [Архитектура](docs/design/AutPlay%20System%20Architecture%20v1.md) · [Развёртывание Sona](docs/operations/DEPLOYMENT.md) · [Резервные копии](docs/operations/BACKUP_RESTORE.md) · [CI и выпуск](docs/operations/CI_RELEASE.md) · [Сообщить об ошибке](https://github.com/Dakstar-cool/AutPlay/issues)

[downloads]: https://github.com/Dakstar-cool/AutPlay/releases/latest
[source-116]: https://github.com/Dakstar-cool/AutPlay/archive/refs/tags/v1.1.6.tar.gz
[source-115]: https://github.com/Dakstar-cool/AutPlay/archive/refs/tags/v1.1.5.tar.gz
[source-114]: https://github.com/Dakstar-cool/AutPlay/archive/refs/tags/v1.1.4.tar.gz
[ffmpeg-source]: https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.bz2
[ffmpeg-build]: https://github.com/wader/static-ffmpeg/blob/06ed6fd0a3b2be35b1ab277cc0243f144c04072f/Dockerfile
[mac-download]: https://github.com/Dakstar-cool/AutPlay/releases/download/v1.1.4/autplay-1.1.4-macos-arm64.dmg
[notes]: docs/release/RELEASE_NOTES_1.1.6.md
[dev-notes]: docs/design/explorations/AutPlay_1.1.6_Plan.md#результаты-проверки-на-galaxy-m52-по-usb
[import]: docs/operations/EXTERNAL_MUSIC_IMPORT.md
[accounts]: docs/operations/GET_STARTED_1.0.17.md#account
[rooms]: docs/development/WAVE_ROOMS.md
[vault]: tools/ACQUISITION_VAULT_BRIDGE.md#music-preservation-watcher
[mac-plan]: docs/operations/MACOS_FEATURE_MATRIX.md
[sona-model]: docs/operations/SONA_OWNER_RECOMMENDATIONS.md
