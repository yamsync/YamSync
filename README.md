<p align="center">
  <img src="docs/icon.png" width="128" height="128" alt="YamSync — неофициальный клиент Яндекс Музыки" style="border-radius: 28px;">
</p>

<h1 align="center">YamSync — альтернативный клиент Яндекс Музыки</h1>

<p align="center">
  <b>Кроссплатформенный плеер и клиент для Яндекс Музыки с офлайн-библиотекой, «Моей Волной», P2P-синхронизацией по Wi-Fi и 10-полосным эквалайзером</b><br>
  Linux, Windows, macOS, Android и iOS • <b>Kotlin Multiplatform</b> + <b>Compose Multiplatform</b>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Kotlin-2.4.10-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Compose-Multiplatform-4285F4.svg?logo=jetpackcompose&logoColor=white" alt="Compose Multiplatform">
  <img src="https://img.shields.io/badge/Platforms-Desktop_%7C_iOS_%7C_Android-2ea44f" alt="Platforms">
  <img src="https://img.shields.io/badge/Storage-Offline--First-blue" alt="Offline-First">
  <img src="https://img.shields.io/badge/Sync-P2P_Wi--Fi-success" alt="P2P Sync">
  <a href="https://t.me/+5PT1eAkb7CxjYzNi">
    <img src="https://img.shields.io/badge/Telegram-Чат-2CA5E0?logo=telegram&logoColor=white" alt="Telegram Chat">
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="License: GPL v3">
  </a>
</p>

---

**YamSync** — быстрый открытый клиент Яндекс Музыки и офлайн-аудиоплеер с поиском по Яндекс Музыке, YouTube Music, SoundCloud и локальным файлам. Слушайте «Мою Волну», «Нашу Волну» и офлайн-волну, сохраняйте треки на диск с тегами и обложками и синхронизируйте фонотеку между ПК и смартфоном по локальной сети Wi-Fi.

> [!NOTE]
> YamSync — независимый проект, не связанный с ООО «Яндекс». Для входа используется ваш собственный аккаунт.

---

## 📸 Скриншоты

<p align="center">
  <table align="center" style="border: none; border-collapse: collapse; margin: 0 auto;">
    <tr align="center" valign="top">
      <td align="center" style="border: none; padding: 6px;">
        <img src="docs/screenshots/tracks_list.png" width="195" alt="Главный экран YamSync с поиском, новыми релизами, быстрым доступом и свежими треками" style="border-radius: 12px; box-shadow: 0 4px 12px rgba(0,0,0,0.3);"><br>
        <sub><b>🏠 Главная</b></sub>
      </td>
      <td align="center" style="border: none; padding: 6px;">
        <img src="docs/screenshots/main_screen.png" width="195" alt="Плеер «Моя волна» с визуализацией звука" style="border-radius: 12px; box-shadow: 0 4px 12px rgba(0,0,0,0.3);"><br>
        <sub><b>🌊 Моя волна</b></sub>
      </td>
      <td align="center" style="border: none; padding: 6px;">
        <img src="docs/screenshots/charts.png" width="195" alt="Музыкальные чарты в YamSync: рейтинг из 100 треков" style="border-radius: 12px; box-shadow: 0 4px 12px rgba(0,0,0,0.3);"><br>
        <sub><b>📈 Чарты</b></sub>
      </td>
      <td align="center" style="border: none; padding: 6px;">
        <img src="docs/screenshots/settings.png" width="195" alt="Оформление YamSync с цветовыми акцентами, оттенком, яркостью и вариантами фона" style="border-radius: 12px; box-shadow: 0 4px 12px rgba(0,0,0,0.3);"><br>
        <sub><b>🎨 Темы и фон</b></sub>
      </td>
    </tr>
  </table>
</p>
<details>
  <summary>Горизонтальный режим и очередь</summary>

  <img src="docs/screenshots/landscape_queue.png" width="100%" alt="Плеер «Моя волна» и очередь треков рядом в горизонтальном режиме">
</details>

---

## 📥 Скачать

Готовые сборки доступны на странице **[GitHub Releases](https://github.com/yamsync/YamSync/releases/latest)**:

| Платформа | Формат | Требования | Загрузка |
| :--- | :--- | :--- | :--- |
| 🤖 **Android** | `.apk` | Android 7.0+ (`arm64-v8a` / `armeabi-v7a`) | [Скачать APK](https://github.com/yamsync/YamSync/releases/latest) |
| 🪟 **Windows** | `.msi` / `.exe` | Windows 10 / 11 (x64) | [Скачать для Windows](https://github.com/yamsync/YamSync/releases/latest) |
| 🐧 **Linux** | `.deb` | Ubuntu, Debian, Linux Mint и др. (x64) | [Скачать для Linux](https://github.com/yamsync/YamSync/releases/latest) |
| 🍏 **macOS** | `.zip` (`aarch64` / `amd64`) | macOS 11+ (Apple Silicon — `aarch64`, Intel — `amd64`) | [Скачать для macOS](https://github.com/yamsync/YamSync/releases/latest) |
| 📱 **iOS** | `.ipa` | iOS 15+ | [Скачать IPA](https://github.com/yamsync/YamSync/releases/latest) |

> [!NOTE]
> **macOS:** распакуйте `.zip` и перетащите `yamsync.app` в папку **Программы (Applications)**. При первом запуске (если macOS предупредит о неизвестном разработчике) откройте *Системные настройки → Конфиденциальность и безопасность → Всё равно открыть* или выполните в терминале `xattr -cr /Applications/yamsync.app`.
>
> **iOS (Sideloading):** `.ipa` устанавливается без джейлбрейка через AltStore, SideStore, Sideloadly, TrollStore или Scarlet.

---

## ✨ Возможности

### 💾 Офлайн-библиотека (Offline-First)
- **Работа без интернета:** сохранённые треки, локальные плейлисты, метаданные и обложки всегда доступны автономно.
- **Выборочное автосохранение в офлайн:** гибкий выбор режима сохранения на диск — только вручную, только любимые треки из YouTube Music / SoundCloud, только после дослушивания (≥80%) или все воспроизводимые треки.
- **Обычные файлы с тегами:** при сохранении на диск записываются теги (ID3v2 / MP4) и обложки высокого разрешения.
- **Свои файлы и экспорт:** поддержка локальных папок (`.mp3`, `.flac`, `.m4a`), внешних плейлистов и экспорт в `.m3u8`.
- **Выбор папки хранения:** нативные диалоги на Desktop/iOS и Storage Access Framework на Android (включая SD-карты).

### 🔄 Синхронизация с Яндекс Музыкой и P2P по Wi-Fi
- **Облако ↔ диск:** скачивание облачных плейлистов в один клик, автосохранение треков при добавлении в локальный плейлист, подбор соответствий при переносе локальных треков в облако и синхронизация лайков — включая автоматический подбор и перенос лайков из YouTube Music и SoundCloud в «Мне нравится» Яндекс Музыки.
- **Чарты и новинки:** чарты, подборки и свежие релизы прямо на главном экране.
- **YamSync P2P:** передача треков, плейлистов и вкусовых предпочтений напрямую между ПК и смартфонами по локальной сети Wi-Fi без проводов и облаков — подключение по QR-коду, сравнение фонотек (Diff), выборочная синхронизация и проверка SHA-256.

### 🎧 Поиск, волны и звук
- **Поиск по нескольким источникам:** ищите, слушайте и сохраняйте треки не только из **Яндекс Музыки**, но и из **YouTube Music**, **SoundCloud** и своей локальной медиатеки.
- **«Моя Волна»:** работает даже без входа и без подписки (базовый режим). Есть фильтры по жанрам/артистам, защита от повторов и опциональная пометка/пропуск ИИ-треков.
- **«Наша Волна»:** собственный рекомендательный режим YamSync поверх YouTube Music и вашей библиотеки. Локальная рекомендательная модель прямо на устройстве подстраивается под ваши вкусы и настроение сессии (без отправки данных на сторонние серверы), работает без подписки и открывает треки, которых нет в Яндекс Музыке (есть режимы «Наша Волна», «Открытия», волна от любого трека и кнопка **«Не в настроение сейчас»**, чтобы пропустить похожие треки в текущей сессии без влияния на долгосрочные вкусы).
- **«Офлайн-волна»:** умный бесконечный поток исключительно из сохранённых треков без интернета — локальная рекомендательная модель подбирает близкие по звучанию и исполнителям композиции с учётом вкусов, а не просто случайно перемешивает файлы.
- **Плеер, выравнивание громкости и 10-полосный эквалайзер:** быстрый потоковый старт, раздельная нормализация и ручная коррекция громкости для Яндекс Музыки и YouTube Music, синхронизированные тексты песен (LRC), честное перемешивание (True Shuffle), очередь «Далее», кроссфейд, таймер сна с плавным затуханием и остановкой после текущего трека, эквалайзер (31 Гц – 16 кГц, ±12 дБ) и фильтры среза Low-Cut / High-Cut.

### 🖥️ Интеграция с ОС и интерфейс
- **Мультимедиа-клавиши и виджеты:** MPRIS2 на Linux, SMTC на Windows, Now Playing / Dynamic Island на iOS, Media3 `MediaLibrarySession` на Android.
- **Android Auto и автомагнитолы:** полноценное дерево библиотеки и волн в Android Auto (вкладки *Главная*, *Волны*, *Медиатека*, *Обзор*, голосовой поиск, автовозобновление и лайк/дизлайк на экране автомобиля), а также кнопки руля и режим PIP на Android-магнитолах.
- **Адаптивный интерфейс:** десктопный, мобильный и автомобильный режимы, светлая/тёмная темы, фоновые узоры и свои обои, ссылки `yamsync://track/<id>`.

---

## 🔑 Авторизация

Для высокого качества, доступа к вашей медиатеке и облачным плейлистам нужен аккаунт Яндекс Плюс:

1. Откройте **Настройки → Авторизация в Яндекс Музыке (OAuth)** и нажмите **«🌐 1. Получить токен в браузере»** (или откройте [прямую ссылку](https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabb9da7144e6792942475a3b68078)).
2. Войдите в аккаунт Яндекса и подтвердите доступ.
3. Скопируйте ссылку из адресной строки браузера (или сам `access_token`), вставьте в приложение и нажмите **«💾 2. Сохранить токен»**.

---

## 🌐 YouTube Music и SoundCloud

В поиске доступны четыре вкладки: **Яндекс**, **SoundCloud**, **YouTube Music** и **На диске**. Треки из YouTube Music и SoundCloud можно слушать, сохранять на диск (в отдельные подпапки `YouTube/` и `SoundCloud/` с тегами и обложками) и добавлять в локальные плейлисты.

- **SoundCloud:** работает из коробки на всех платформах — дополнительные утилиты не требуются.
- **YouTube Music:** для воспроизведения и сохранения треков на всех платформах (Desktop, Android, iOS) укажите адрес **YouTube Gateway** в **Настройки → Сеть**; на Desktop в качестве альтернативы без шлюза можно включить локально установленный **`yt-dlp`**.

---

## ❓ FAQ

<details>
<summary><b>Чем YamSync отличается от официального приложения на Electron?</b></summary>
<p>YamSync написан на Compose Multiplatform, потребляет заметно меньше памяти и CPU, работает в режиме Offline-First с локальной медиатекой, умеет синхронизировать музыку по Wi-Fi между ПК и телефоном и имеет 10-полосный эквалайзер.</p>
</details>

<details>
<summary><b>Можно ли пользоваться приложением полностью офлайн?</b></summary>
<p>Да. Все сохранённые треки, локальные плейлисты и добавленные папки лежат обычными файлами на диске и воспроизводятся без доступа к сети и серверам Яндекса.</p>
</details>

<details>
<summary><b>Как передать музыку между ПК и смартфоном по Wi-Fi?</b></summary>
<p>Подключите оба устройства к одной сети Wi-Fi, откройте «Устройства» на главном экране, покажите QR-код на одном устройстве и отсканируйте на другом. После этого можно синхронизировать отдельные плейлисты, треки или всю медиатеку сразу.</p>
</details>

<details>
<summary><b>Нужна ли подписка Яндекс Плюс для работы волн?</b></summary>
<p>Без входа в аккаунт и без подписки работают <b>«Наша Волна»</b> (через YouTube Music и локальные файлы) и <b>«Офлайн-волна»</b> (по сохранённым трекам). Вход в аккаунт Яндекса открывает доступ к облачной библиотеке, настройкам и <b>«Моей Волне»</b> Яндекса, а подписка Яндекс Плюс — к повышенному качеству аудио и волнам/трекам, ограниченным сервером Яндекса.</p>
</details>

<details>
<summary><b>Как включить YamSync в Android Auto после установки APK?</b></summary>
<p>Поскольку APK устанавливается вне Google Play, откройте на телефоне <b>Настройки → Android Auto</b>, прокрутите вниз и нажмите 10 раз на пункт <b>«Версия»</b> для включения режима разработчика, затем в меню (три точки) откройте <b>«Настройки для разработчиков»</b> и включите <b>«Неизвестные источники»</b>. После этого YamSync появится в списке аудиоприложений автомобиля.</p>
</details>

<details>
<summary><b>Где хранится OAuth-токен?</b></summary>
<p>Только локально на вашем устройстве. Он отправляется напрямую на серверы Яндекс Музыки по HTTPS; сторонних серверов и телеметрии в приложении нет.</p>
</details>

---

## 🛠 Стек и структура проекта

- **Стек:** Kotlin 2.x, Compose Multiplatform (Material 3), Ktor / OkHttp, ZXing, JavaFX + IIR DSP (Desktop), AVFoundation (iOS), Media3 ExoPlayer & MediaLibraryService (Android).
- **`:core`** — сетевой клиент Яндекс Музыки, SoundCloud, клиент YouTube Gateway (с опциональной поддержкой локального `yt-dlp` на Desktop) и модели данных.
- **`:shared`** — общая бизнес-логика, Compose UI, менеджеры плейлистов, P2P-синхронизации, очереди и платформенные реализации (`jvmMain`, `androidMain`, `iosMain`).
- **`:desktopApp`**, **`:androidApp`**, **`:iosApp`** — точки входа и сборка под конкретные платформы.

---

## 📦 Сборка из исходников

Требуется **JDK 21** (плюс Android SDK для Android или Xcode для iOS).

> [!TIP]
> На Desktop для бесшовного кроссфейда и воспроизведения FLAC / AAC / M4A рекомендуется установить **FFmpeg** (`apt`/`pacman`/`dnf install ffmpeg`, `brew install ffmpeg` или `winget install Gyan.FFmpeg`).

```bash
# Desktop: запуск и сборка установщика (desktopApp/build/compose/binaries/main/)
./gradlew :desktopApp:run
./gradlew :desktopApp:packageDistributionForCurrentOS

# Android: сборка APK и установка на устройство
./gradlew :androidApp:assembleRelease
./gradlew :androidApp:installDebug

# iOS: открыть iosApp/iosApp.xcodeproj в Xcode и нажать Cmd + R (или собрать через Gradle)
./gradlew :shared:compileKotlinIosArm64
```

---

## 🗺️ Планы развития

- [x] ⏱️ Таймер сна (Sleep Timer)
- [x] 🚗 Поддержка Android Auto
- [ ] 🌊 Развитие «Нашей Волны» и офлайн-рекомендаций
- [ ] 💾 Резервное копирование настроек и перенос профиля между устройствами

---

## 💬 Сообщество

Обсуждение обновлений, идеи и помощь по настройке — в Telegram-чате:

<p align="center">
  <a href="https://t.me/+5PT1eAkb7CxjYzNi">
    <img src="https://img.shields.io/badge/Telegram-Вступить_в_чат-2AABEE?style=for-the-badge&logo=telegram&logoColor=white" alt="Telegram Chat" height="38">
  </a>
</p>

---

## 🌍 English

**YamSync** is an unofficial, open-source **Yandex Music client** and music player for **Linux, Windows, macOS, Android and iOS**, built with Kotlin Multiplatform and Compose Multiplatform. It supports My Wave radio, offline tracks and playlists, local library, Wi-Fi P2P sync, external sources (YouTube Music, SoundCloud), a 10-band equalizer and crossfade. Not affiliated with Yandex.

---

## 🙏 Благодарности

- Команде **[yt-dlp](https://github.com/yt-dlp/yt-dlp)** — за открытый инструмент для работы с аудиопотоками YouTube, поддерживаемый в YamSync как опциональный локальный источник на Desktop.
- **alexeyfv** и проекту **[Slopless](https://github.com/alexeyfv/slopless)** — за открытый датасет ИИ-исполнителей и API детектора.
- **[Hazzz895](https://github.com/Hazzz895)**, автору **[FckCensor](https://github.com/Hazzz895/FckCensor)** и **[FckCensorData](https://github.com/Hazzz895/FckCensorData)**, а также участникам сообщества (**[Diramix](https://github.com/Diramix)**, **[S4YN3X/F_ckCensor](https://github.com/S4YN3X/F_ckCensor)** и **[fcensor-data](https://github.com/fcensor-data/FkCensorData)**) — за идею, открытый формат списков `list_v2.json` и поддержку баз для опционального дополнения FckCensor.

---

## 📄 Лицензия и дисклеймер

Распространяется под лицензией **GPL-3.0** ([LICENSE](LICENSE)).

Проект создан в ознакомительных и образовательных целях, является неофициальным и не связан с ООО «Яндекс». Все права на товарные знаки и медиаконтент принадлежат их правообладателям. Используйте приложение в соответствии с условиями сервисов и законодательством вашей страны.
