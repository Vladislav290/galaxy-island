# Galaxy Island

Островок в стиле Dynamic Island для смартфонов Samsung Galaxy. Нативный Android: Kotlin, Canvas, Compose для настроек. Без root, без рекламы, без доступа в интернет (разрешение `INTERNET` не запрашивается).

- Android 10 и новее (`minSdk 29`, `targetSdk 36`).
- Языки: русский и английский.
- От NoBar не зависит, SystemUI не меняет.

<p>
  <img src="docs/images/player.png" width="24%" alt="Плеер">
  <img src="docs/images/torch.png" width="24%" alt="Фонарик">
  <img src="docs/images/split.png" width="24%" alt="Таймер и музыка">
  <img src="docs/images/charging.png" width="24%" alt="Зарядка">
</p>

Картинки получены из тестов отрисовки на ПК, это не снимки с телефона.

Что проверено, а что нет, написано в [docs/TESTING.md](docs/TESTING.md). Чего Android не позволяет, написано в [docs/LIMITATIONS.md](docs/LIMITATIONS.md).

## Установка

1. Скопируйте APK на телефон и откройте его. Разрешите установку из этого источника.
2. Откройте Galaxy Island → «Открыть разрешения».
3. Включите **службу специальных возможностей** (раздел «Установленные приложения») и **доступ к уведомлениям**.
4. Если переключатель серый: сведения о приложении → ⋮ → «Разрешить доступ к настройкам». Так Android 13+ защищает приложения, установленные из файла.
5. Если One UI останавливает островок: сведения о приложении → «Батарея» → «Не ограничено».

Если мешает Now Bar, его активности отключаются в настройках экрана блокировки One UI. Приложение само ничего в системе не отключает.

## Управление

| Жест | Действие |
|---|---|
| Касание | Открыть связанное приложение (фонарик: открыть панель) |
| Долгое нажатие | Раскрыть панель |
| Свайп вверх | Свернуть панель или убрать активность |
| Свайп вбок | Поменять местами две активности; если она одна, убрать её |
| Долгое нажатие или свайп вбок на пустом островке | Вернуть убранные активности |
| Свайп вниз | Открыть шторку |
| Касание вне панели | Свернуть панель |

## Сборка

Нужны JDK 21 и Android SDK (platform 37.0, build-tools 36.0.0). Путь к SDK задаётся в `ANDROID_HOME` или `local.properties`.

```powershell
.\gradlew.bat :core:test
```

```powershell
.\gradlew.bat assembleRelease bundleRelease
```

Если проект лежит глубоко в папках Windows, добавьте короткий путь для файлов сборки: `"-Pisland.buildRoot=C:\island-build"`.

**Подпись.** Без ключа release-сборка подписывается локальным отладочным ключом: её можно установить, но нельзя опубликовать в магазине. Чтобы подписать своим ключом, создайте `keystore.properties` в корне проекта с полями `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. В Git этот файл не попадает.

## Устройство проекта

`core` — чистый Kotlin без Android, полностью тестируется на ПК. `app` — Android.

| Компонент из ТЗ | Где находится |
|---|---|
| IslandCore | `app/IslandApp.kt`: единственный владелец состояния |
| ActivityManager, ActivityScheduler | `core/StateMachine.kt` |
| GeometryEngine | `core/Geometry.kt`, чтение экрана в `app/Overlay.kt` |
| PhysicsEngine, AnimationEngine | `core/Physics.kt` |
| IslandRenderer | `app/IslandView.kt`, `app/ContentPainter.kt` |
| MediaEngine | `app/MediaEngine.kt` |
| NotificationEngine | `app/NotificationEngine.kt` |
| CallEngine, NavigationEngine, DownloadEngine | адаптеры в `core/Adapters.kt` |
| TimerEngine, StopwatchEngine | `core/Clocks.kt`, `app/TimerEngine.kt` |
| FlashlightEngine, BatteryEngine, BluetoothEngine | `app/DeviceEngines.kt` |
| SamsungIntegration | поведение определяется по возможностям устройства, а не по модели: `Overlay.kt`, `VisibilityPolicy` |
| PermissionManager, SettingsEngine, DiagnosticsEngine | `app/SettingsActivity.kt` (`Access`), `app/IslandApp.kt` |

Поток данных один: источник → `IslandEvent` → `IslandReducer` (чистая функция) → `IslandState` → `Scene` → отрисовка. События обрабатываются по одному в главном потоке.

### Отступления от ТЗ и причины

- **Rust, NDK и JNI не используются.** На кадр приходится шаг шести пружин и нескольких коэффициентов прозрачности. Вызов через JNI не дал бы выигрыша, а ТЗ просит применять Rust только там, где польза подтверждена.
- **`DynamicAnimation` заменён своей пружиной** с точным решением уравнения. Все размеры двигаются по одним часам, сохраняют скорость при прерывании и проверяются на ПК.
- **Foreground service не нужен.** Службу специальных возможностей держит и перезапускает сама система.

### Как добавить поддержку приложения

Реализуйте `NotificationAdapter` (одна функция: уведомление → активность) и передайте его в `AdapterRegistry`. Пример есть в тесте `customAdapterWins`.
