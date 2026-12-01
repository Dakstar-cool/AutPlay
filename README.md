<p align="center"><img src="assets/readme/autplay-logo.svg" width="72" height="72" alt="Логотип AutPlay"></p>
<h1 align="center">AutPlay</h1>

<p align="center"><strong>Музыкальная библиотека и плеер для Android и Mac</strong></p>

Слушайте свою музыку офлайн и собирайте плейлисты в AutPlay. На Android откройте **«Моя музыка»**, чтобы включить волну по своей коллекции или найти трек в избранном. Личный сервер **Sona** добавляет импорт плейлистов по ссылке, потоковое воспроизведение из Vault и комнаты для совместного прослушивания.

**[Скачать для Android][apk]** · **[Скачать для Mac][dmg]** · [Пакет Sona для Linux][sona] · [Что нового в 1.0.27][notes]

Android 8.0 и новее · Mac с Apple Silicon и macOS 13 и новее · Sona для Linux x86-64.

## Интерфейс

<p align="center">
  <a href="assets/readme/android-home.webp"><img src="assets/readme/android-home.webp" width="30%" alt="Android. Главная с треком Walkways и подборками по настроению"></a>
  <a href="assets/readme/android-player.webp"><img src="assets/readme/android-player.webp" width="30%" alt="Android. Развёрнутый плеер с обложкой All For You, оценками и таймером сна"></a>
  <a href="assets/readme/android-album-download.webp"><img src="assets/readme/android-album-download.webp" width="30%" alt="Android. Альбом Renaissance с индикатором загрузки рядом с кнопкой воспроизведения"></a>
</p>

**Android.** Главная, плеер и загрузка альбома. Нажмите на снимок, чтобы рассмотреть экран.

<p align="center"><a href="assets/readme/mac-library.webp"><img src="assets/readme/mac-library.webp" width="740" alt="Mac Community. Библиотека с импортом файлов и папок, поиском и панелью текущего трека"></a></p>

**Mac Community.** Библиотека и управление воспроизведением в одном окне.

## Возможности

<a id="start"></a>

### Библиотека и плеер

- **Первый трек.** На Android в **«Моей музыке»** выберите **«Добавить локальный трек»** и укажите аудиофайл. На Mac перетащите файлы или папку в библиотеку. Плеер скопирует музыку и сохранит оригиналы.
- **«Моя музыка» на Android.** «Моя волна по коллекции» собирает очередь из ваших треков. Ниже видны избранные записи и любимые исполнители по времени прослушивания. Через плитки можно перейти к трекам, плейлистам, альбомам и загрузкам.
- **Плейлисты на Android.** Перетащите запись, чтобы изменить порядок. После удаления у вас есть пять секунд на отмену. В большом плейлисте первые записи появляются, пока приложение подгружает следующие.
- **Очередь и управление.** Доступны очередь, повтор, перемешивание и таймер сна. На Android можно перемотать трек прямо с главной, оценить его в уведомлении и вернуться к сохранённой позиции после перезапуска.
- **«Моя волна» на главной.** Выберите настроение или просто нажмите Play. На Android волна продолжает очередь и чередует исполнителей, когда есть подходящие записи. На Mac доступна локальная волна, а подключённый аккаунт может получать подборки Sona.
- **История и статистика.** На Android можно просмотреть историю аккаунта, увидеть любимых исполнителей и жанры, если они указаны в метаданных.
- **Перенос плейлистов.** Файл `.autplaylist` сохраняет порядок записей между Android и Mac. Перед добавлением можно проверить состав. Для воспроизведения получателю нужен доступ к самим трекам.

<a id="server"></a>

### Каталог, импорт и офлайн-загрузки с Sona

- **Исполнители и релизы.** Из карточки артиста можно перейти к дискографии и совместным записям. «Новинки для вас» показывает релизы знакомых исполнителей.
- **Трек-листы альбомов.** Откройте издание, чтобы посмотреть диски, порядок треков и доступность записей в вашем Vault. При нескольких совпадениях можно выбрать издание MusicBrainz или Discogs.
- **Импорт по ссылке.** Проверьте состав коллекции из Яндекс Музыки, Spotify или SoundCloud перед сохранением. Для импортированных записей Sona подбирает совместимое аудио, которое уже есть в Vault. Возможность прочитать коллекцию зависит от источника и настроек доступа. [Возможности источников][import]
- **Дискографии.** В Android можно поставить загрузку дискографии на паузу, продолжить с сохранённого места или отменить оставшуюся работу. Уже полученные записи остаются в Vault.
- **Загрузки на устройство.** Сохраните доступную музыку из каталога для прослушивания без сети. На Android виден ход загрузки трека или коллекции. Если скачалась только часть плейлиста, можно повторить загрузку.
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

[apk]: https://github.com/Dakstar-cool/AutPlay/releases/download/v1.0.27/autplay-1.0.27-production.apk
[dmg]: https://github.com/Dakstar-cool/AutPlay/releases/download/v1.0.27/autplay-1.0.27-macos-arm64.dmg
[sona]: https://github.com/Dakstar-cool/AutPlay/releases/download/v1.0.27/autplay-server-v1.0.27.docker.tar.gz
[notes]: docs/release/RELEASE_NOTES_1.0.27.md
[import]: docs/operations/EXTERNAL_MUSIC_IMPORT.md
[accounts]: docs/operations/GET_STARTED_1.0.17.md#account
[rooms]: docs/development/WAVE_ROOMS.md
[vault]: tools/ACQUISITION_VAULT_BRIDGE.md#music-preservation-watcher
[mac-plan]: docs/operations/MACOS_FEATURE_MATRIX.md
[sona-model]: docs/operations/SONA_OWNER_RECOMMENDATIONS.md
