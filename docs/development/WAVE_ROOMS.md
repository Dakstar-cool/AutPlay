# Разработка комнат совместного прослушивания

Здесь описана совместная работа Android и Sona в исходниках 1.1.7.
Пользовательский сценарий приведён в [README](../../README.md#rooms).

## Последние изменения

- Экран комнаты позволяет создать комнату, войти по коду, поделиться приглашением,
  выбрать музыку из медиатеки и увидеть текущую очередь с локальной доступностью треков.
- Ведущий запускает воспроизведение, ставит его на паузу, готовит следующий трек
  и закрывает комнату с подтверждением; участник видит очередь и может выйти.
- Снимки обычной и гостевой комнаты содержат `playback_command`: сохранённую команду
  с `sequence`, `kind` и `payload`. После переподключения клиент восстанавливает
  воспроизведение, учитывая уже применённую последовательность команд.
- Позднее подключение учитывает прошедшее время трека; обновление срока действия
  синхронизации сохраняет ранее принятую монотонную точку старта.
- При выходе восстанавливаются прежняя личная очередь и позиция. Если пользователь
  уже включил новую обычную очередь, восстановление её не заменяет.

## Фото участников

Выберите фото в настройках профиля. В открытой комнате нажмите «Показать моё фото участникам с аккаунтом». Участники этой комнаты увидят миниатюру и имя в течение нескольких секунд. Выбор другого снимка обновляет опубликованную миниатюру. «Скрыть моё фото» и удаление фото в профиле убирают её.

Sona проверяет аккаунт, устройство и действующее членство при каждом запросе. Гости по ссылке и заблокированные аккаунты доступа к снимку не имеют. Миниатюра хранится в памяти процесса API до выхода устройства, закрытия комнаты или окончания её срока. После перезапуска Sona можно поделиться ещё раз.

## Приглашения и заявки внутри приложения

В Android 1.1.7 приглашения видны в разделе «Комнаты», заявки в друзья — в разделе
«Друзья». Приложение получает их из `GET /api/v1/social/snapshot` при открытии и
возврате на экран. Пока приложение видно, оно обновляет данные раз в минуту.
Пользователь также может обновить список вручную. Sona ограничивает число запросов
снимка до 60 за 15 минут на аккаунт с учётом всех его устройств.

У получателя должна быть включена возможность принимать приглашения
(`invite_availability_enabled`). Приглашение действует до 10 минут в пределах срока
жизни комнаты. При закрытии комнаты или смене ведущего снимок показывает
`UNAVAILABLE` для ещё не принятого приглашения. При входе Sona повторно проверяет
состояние комнаты и права получателя.

Если получатель отключил приглашения или уже вошёл в комнату по коду с другого
устройства, только он видит приглашение как недоступное. Отправитель сохраняет
возможность отзыва. При повторном разрешении приглашений или выходе из комнаты
до истечения срока получатель снова может воспользоваться приглашением.
Приглашая друзей после передачи комнаты, новый ведущий освобождает места,
занятые приглашениями прежнего ведущего. Занятые параллельной операцией записи
проверяются при следующей отправке.

Входящая заявка в друзья действует до 14 дней.
Для входящих и исходящих заявок передаются `request_id` и `expires_at`.
Когда `GET /social/snapshot` возвращает `supports_expected_request_id: true`,
Android передаёт идентификатор показанной заявки в `expected_request_id` при
принятии, отказе и отзыве. Sona проверяет направление, срок и идентификатор
под блокировкой. Если заявку уже заменили, ответ `409 friend_request_unavailable`
вызывает однократное обновление списка. Решение по новой заявке принимает пользователь.
С Sona 1.1.6 клиент отправляет прежнюю команду по аккаунту. В этом режиме сервер
не различает две последовательные заявки между показом списка и нажатием.
Старый сервер может не передать срок исходящей заявки. Тогда клиент проверяет
её при очередном обновлении. Для проверки доступности комнаты после закрытия
и смены ведущего нужен обновлённый сервер. Если обновление списка не удалось, Android скрывает
действия по заявкам и приглашениям до успешного ответа. Список уже подтверждённых
друзей остаётся на экране. [Проверка двух клиентов](WAVE_ACTIVITY_DEVICE_TEST.md#кнопки-в-комнатах-и-списке-друзей)

Для перехода с прежней версии обновите и Android, и Sona. В 1.1.7 события видны
только внутри приложения. Sona больше не ставит эти события в очереди фоновой
доставки и не обрабатывает старые очереди. Параметры `AUTPLAY_WAVE_PUSH_*`
игнорируются, файл токена не требуется. В снимке `push_origin` равен `null`.
Старая команда регистрации `PUT /api/v1/social/wave-push` возвращает HTTP 410
с кодом `wave_push_unavailable`. Авторизованный `DELETE` по этому пути удаляет
прежнюю подписку текущего устройства и связанные с ней задания доставки.
Повторный вызов также возвращает `{"registered": false}`. Приглашения, заявки
и подписки других устройств сохраняются.

Воспроизведение и события открытой комнаты по WebSocket продолжают работать независимо
от обновления списка приглашений. Проверяйте [HTTP-маршруты](../../server/tests/runtime/test_social_http.py)
и [обновление со старыми подписками на PostgreSQL](../../server/tests/postgresql/test_social_s1c.py).

## Где находится код

| Область | Точка входа |
| --- | --- |
| Экран, ввод кода, выбор треков и действия | [MainWaveUi.kt](../../apps/android/src/main/kotlin/app/autplay/MainWaveUi.kt) |
| Создание, вступление, очередь и восстановление | [WaveCoordinator.kt](../../apps/android/src/main/kotlin/app/autplay/application/wave/WaveCoordinator.kt) |
| Авторизованный HTTP/WS transport | [OkHttpWaveTransport.kt](../../apps/android/src/main/kotlin/app/autplay/application/wave/OkHttpWaveTransport.kt) |
| Подготовка Media3 и привязка к очереди | [WavePlaybackExecutor.kt](../../apps/android/src/main/kotlin/app/autplay/application/wave/WavePlaybackExecutor.kt), [WaveMediaAdapters.kt](../../apps/android/src/main/kotlin/app/autplay/playback/WaveMediaAdapters.kt) |
| Часы и коррекция позиции | [WaveCore.kt](../../shared/domain/src/commonMain/kotlin/app/autplay/domain/wave/WaveCore.kt), [WaveDriftMonitor.kt](../../shared/domain/src/commonMain/kotlin/app/autplay/domain/wave/WaveDriftMonitor.kt) |
| Гостевая сессия Android | [GuestRoomRuntime.kt](../../apps/android/src/main/kotlin/app/autplay/application/guestroom/GuestRoomRuntime.kt) |
| Серверный runtime и сохранённая команда | [wave.py](../../server/src/autplay/adapters/postgresql/wave.py), [wave_timeline.py](../../server/src/autplay/application/wave_timeline.py) |
| Обычный и гостевой HTTP/WS API | [wave_http.py](../../server/src/autplay/entrypoints/wave_http.py), [guest_room_http.py](../../server/src/autplay/entrypoints/guest_room_http.py) |

## Контракты и границы

Начните с [Wave Protocol v1](../design/AutPlay_Wave_Protocol_v1.md),
[ADR-026](../adr/ADR-026-p13-wave-room-clock-and-recovery.md),
[OpenAPI](../../contracts/openapi/v1/autplay-wave.openapi.json) и
[ADR-043 о гостевом доступе](../adr/ADR-043-s1d-guest-room-capability-runtime.md).
Протокол содержит исторический статус этапа P13; наличие текущего маршрута или поля
сверяйте с OpenAPI, кодом и тестами соответствующего изменения.

PostgreSQL владеет участниками, версией очереди и упорядоченными командами.
REST принимает изменения и возвращает снимки состояния; WebSocket сообщает об изменении,
но не заменяет сохранённую команду. Android Room хранит локальную проекцию,
Media3 исполняет воспроизведение и загрузки, WorkManager обслуживает отложенные задачи.
Журнал offline-синхронизации не используется как журнал живой комнаты.

Сохраняйте следующие свойства при изменениях:

1. **Разделяйте доступ к комнате и музыке.** Десятисимвольный код — идентификатор
   для входа приглашённого аккаунта, а не разрешение на чужой Vault. Гость использует
   отдельную capability и [формат приглашения](../../contracts/social/v1/guest-document.schema.json).
   Гостевые секреты не восстанавливаются из локальной Room-проекции.
2. **Сохраняйте порядок и повторяемость команд.** Учитывайте `room_epoch`, `queue_version`
   и последовательность; повторное уведомление или снимок не должны запускать один `PLAY`
   повторно. Пропуск событий требует нового снимка.
3. **Проверяйте источник перед стартом.** Подходят читаемый локальный файл, готовая загрузка
   или заново авторизованный поток Vault. Готовность привязана к устройству, версии очереди
   и её элементу. Недоступная музыка или нестабильные часы не должны давать успешный старт.
4. **Планируйте по монотонным часам.** Коррекция использует свежую позицию Media3;
   она допустима только для текущего элемента активной очереди `WAVE` или `GUEST_WAVE`.
   Не переносите её на личную очередь и не сдвигайте принятую точку старта при продлении lease.
5. **Сохраняйте личное воспроизведение.** Выход, закрытие, смена привязки или поздний callback
   не должны перезаписать более новую очередь, библиотеку или состояние другой комнаты.

Ограничения v1: **8 активных устройств**, **100 элементов очереди**, срок комнаты
**до 6 часов**; предварительная подготовка — текущий и до трёх следующих треков,
не более двух одновременных предварительных загрузок. Ведущий управляет очередью;
голосование и редактирование очереди участниками в этот сценарий не входят.

## API для навигации

Все пути ниже имеют префикс `/api/v1`; тела и ответы сверяйте с OpenAPI.

| Действие | Метод и путь |
| --- | --- |
| Создать / войти по коду | `POST /wave/rooms`, `POST /wave/rooms/join` |
| Восстановить снимок | `GET /wave/rooms/{room_id}/snapshot` |
| Изменить очередь или отправить команду | `POST /wave/rooms/{room_id}/commands` |
| Передать готовность / согласовать старт | `POST /wave/rooms/{room_id}/availability`, `POST /wave/rooms/{room_id}/start` |
| Согласовать часы / передать timing | `POST /wave/clock`, `POST /wave/rooms/{room_id}/timing` |
| Выйти / закрыть / передать роль ведущего | `POST /wave/rooms/{room_id}/leave`, `/close`, `/host-transfer` |
| Получить события открытой комнаты | WebSocket `/wave/rooms/{room_id}/events` |
| Проверить приглашения и заявки в друзья | `GET /social/snapshot` |
| Создать гостевое приглашение | `POST /social/guest-documents` |
| Активировать приглашение | `POST /wave/guest/redeem` |
| Гостевой снимок и события комнаты | `GET /wave/guest/rooms/{room_id}/snapshot`, WebSocket `/wave/guest/rooms/{room_id}/events` |

Обычные маршруты требуют сессию устройства; гостевые маршруты имеют отдельную проверку
capability. Коды комнат, приглашения, токены и приватные адреса не должны попадать в логи
или примеры документации.

<a id="checks"></a>

## Проверки

Команды запускаются из корня репозитория с закреплённым окружением из
[README](../../README.md#developers). Для полного серверного контура:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\check.ps1 -ServerOnly
```

```bash
bash scripts/check.sh --server-only
```

Эти команды используют собственный временный Compose-проект PostgreSQL и удаляют
его ресурсы после проверки. Не подставляйте production-базу в тестовое окружение.

Для быстрой проверки формата и HTTP/WS поведения перед полным прогоном:

```powershell
uv run --frozen python -m pytest tests/contract/test_wave_contract_v1.py
uv run --project server --frozen python -m pytest -c server/pyproject.toml server/tests/test_wave.py server/tests/runtime/test_wave_http.py server/tests/runtime/test_guest_room_http.py
```

Те же команды `uv` подходят для Bash. Они не заменяют PostgreSQL-тесты
[test_wave_runtime.py](../../server/tests/postgresql/test_wave_runtime.py) и
[test_guest_room_s1d.py](../../server/tests/postgresql/test_guest_room_s1d.py).

Android gate для unit-тестов, lint и debug-сборки:

```powershell
.\gradlew.bat --no-daemon --console=plain --max-workers=1 --dependency-verification=strict lintDebug testDebugUnitTest assembleDebug
```

```bash
./gradlew --no-daemon --console=plain --max-workers=1 --dependency-verification=strict lintDebug testDebugUnitTest assembleDebug
```

После изменения экранов или исполнения Media3 нужны instrumentation-тесты на устройстве
либо эмуляторе; unit-тесты не доказывают реальное воспроизведение. В соответствующем
тестовом окружении запускайте `connectedDebugAndroidTest` через wrapper с теми же
ограничениями одного worker и строгой проверки зависимостей. Канонический пример —
[CI / Android connected](../../.github/workflows/ci-android-connected.yml),
который проверяет устройство с Android API 26.

| Что проверять | Тесты |
| --- | --- |
| Ввод кода, ID участников, transport и привязка коррекции | [WaveRoomInputTest](../../apps/android/src/test/java/app/autplay/WaveRoomInputTest.kt), [OkHttpWaveTransportTest](../../apps/android/src/test/java/app/autplay/application/wave/OkHttpWaveTransportTest.kt), [WavePlaybackAnchorTest](../../apps/android/src/test/java/app/autplay/application/wave/WavePlaybackAnchorTest.kt), [WaveDriftMonitorTest](../../shared/domain/src/jvmTest/kotlin/app/autplay/domain/wave/WaveDriftMonitorTest.kt) |
| Создание, выбор музыки, роли и подтверждение закрытия | [WaveRoomScreenTest](../../apps/android/src/androidTest/kotlin/app/autplay/ui/WaveRoomScreenTest.kt) |
| Старт и пауза на реальном Media3, следующий трек, переподключение и личная очередь | [WaveRoomLifecycleTest](../../apps/android/src/androidTest/kotlin/app/autplay/application/wave/WaveRoomLifecycleTest.kt) |
| Отзыв приглашения, заявки и удаление из друзей на двух клиентах | [Сценарий с двумя QA-установками](WAVE_ACTIVITY_DEVICE_TEST.md#приглашения-и-заявки-двух-аккаунтов) |
| Модель трёх устройств, часы и порядок команд | [P13WaveRuntimeTest](../../apps/android/src/androidTest/kotlin/app/autplay/domain/wave/P13WaveRuntimeTest.kt) |
| Снимок с `playback_command`, WS и гостевой доступ | [test_wave_http.py](../../server/tests/runtime/test_wave_http.py), [test_guest_room_http.py](../../server/tests/runtime/test_guest_room_http.py), [test_wave_contract_v1.py](../../tests/contract/test_wave_contract_v1.py) |

Результаты старых прогонов относятся к их исходникам и окружению. После изменения
контракта, transport или исполнения проверяйте соответствующие сценарии заново.
Подпись, упаковка и выпуск описаны в [CI_RELEASE](../operations/CI_RELEASE.md);
развёртывание — в [DEPLOYMENT](../operations/DEPLOYMENT.md).
