<div align="center">
  <img src="docs/images/logo.png" alt="Together P2P Logo" width="128" height="128" />
  <h1>Together P2P</h1>
  <p><strong>Приватная карта для двоих без серверов, регистрации, рекламы и трекеров</strong></p>
  <p>
    Прямая P2P-связь через встроенный <strong>Tor Onion v3</strong> + <strong>Snowflake / obfs4</strong> · Сквозное шифрование <strong>X25519 + ChaCha20-Poly1305</strong> · Выбираемая карта (<strong>MapLibre / OpenFreeMap</strong> и опционально Google Maps) · Автообновление через <strong>GitHub Releases</strong>
  </p>
</div>

---

## Скриншоты приложения

| Приветствие | Раскрытие геолокации (Play) | Мастер доступов и автозапуска |
| :---: | :---: | :---: |
| <img src="docs/images/screen_welcome.png" width="240" alt="Экран приветствия" /> | <img src="docs/images/screen_disclosure.png" width="240" alt="Экран раскрытия геолокации" /> | <img src="docs/images/screen_permissions.png" width="240" alt="Мастер разрешений и OEM-автозапуска" /> |

| Анонимный профиль (без EXIF) | Взаимное QR-сопряжение (A ↔ B) |
| :---: | :---: |
| <img src="docs/images/screen_profile.png" width="240" alt="Анонимный профиль" /> | <img src="docs/images/screen_pairing.png" width="240" alt="Взаимное сопряжение QR" /> |

---

## Ключевые особенности

- **Нулевая серверная инфраструктура:** нет центрального бэкенда, аккаунтов, телефона, e-mail, аналитики, рекламы или push-сервисов Google/Firebase. Устройства находят друг друга напрямую через свои скрытые сервисы Tor v3 (`.onion`).
- **Криптозащита уровня «только для двоих»:**
  - Взаимный обмен ключами `A ↔ B` (QR или ссылка `tg2p://pair?...`) активирует **Tor v3 Client Authorization** (`authorized_clients/*.auth`) — посторонний узел сети Tor даже не может установить соединение со скрытым сервисом.
  - Интерактивная сверка **SAS** (4 эмодзи и 6 цифр) защищает от подмены при передаче кода (MITM).
  - Каждое подключение генерирует новый **эфемерный ключ прямой секретности** (`X25519` + `HKDF-SHA256` + `ChaCha20-Poly1305`) со строгим 64-битным счётчиком кадров и фиксированными бакетами размера (`512` / `2048` / `16384` байт).
- **Устойчивость к блокировкам и ротация:** встроенная библиотека `tor-android` + `IPtProxy` с автоматическим каскадом на **Snowflake** или пользовательские мосты **obfs4**, плюс опциональная ежедневная ротация `.onion`-адресов.
- **Экономия батареи и автозапуск:** системный `LocationManager` (без `play-services-location`), гибридный duty-cycle (спящие окна при неподвижности + мгновенное пробуждение по движению и «Лайв»-режим), мастер OEM-автозапуска (Infinix/Tecno, Xiaomi, Huawei, Samsung, OPPO/Realme) и восстановление после перезагрузки (`BootRestoreWorker`).
- **Выбираемая карта:** по умолчанию приватная связка **MapLibre + OpenFreeMap** (светлая, тёмная, спутник или свой стиль) с лимитом кэша (3 000 тайлов / 50 МБ) и опциональной загрузкой тайлов через Tor SOCKS5h без утечки DNS. В настройках или с экрана карты доступно явное переключение провайдера (включая опциональную сборку с Google Maps).
- **Автономная безопасность:** база данных **SQLCipher AES-256**, ключи в **Android Keystore (AES-256-GCM)**, очистка EXIF-метаданных из фото аватара (через системный Photo Picker без `READ_MEDIA_IMAGES`), блокировка входа (`BiometricPrompt` / PIN + `FLAG_SECURE`) и кнопка экстренного удаления всех ключей и базы.
- **Пространство для двоих (v1.5.0):** мгновенные эмоции и кнопка **«Ответить ❤️»** прямо из шторки уведомлений, короткие **заметки настроения** (автосброс 2–24 ч), **«Наши места»** с локальными уведомлениями о прибытии, счётчик **«Вместе N дней»**, оффлайн-история маршрутов с доотправкой и сводкой **«Вместе сегодня»**, нативный виджет рабочего стола и быстрая многопоточная загрузка обновлений с GitHub Releases.

---

## Варианты сборки и автообновление

Проект разделён на два flavor-варианта, подписанных единым постоянным релизным ключом (**RSA-4096 / APK Signature Scheme v3**):

| Вариант | Автообновление через GitHub Releases | `REQUEST_INSTALL_PACKAGES` | Назначение |
| :--- | :--- | :--- | :--- |
| **`github`** | Включено (проверяет новые релизы, сравнивает SemVer, скачивает APK, сверяет `SHA256SUMS.txt` и сертификат подписи перед установкой) | Да (`app/src/github/AndroidManifest.xml`) | Прямая установка из GitHub Releases с автообновлением |
| **`play`** | Отключено | **Нет** | Публикация в Google Play в полном соответствии с политиками (`targetSdk 36`, 16 KB ELF alignment) |

### Проверка подписи релизного APK

Публичный отпечаток SHA-256 официального ключа подписи релизов:

```text
Signer #1 DN: CN=Together P2P, O=Together P2P Open Source, L=Bishkek, C=KG
SHA-256:      dc58aead43ebfb208d6faa24032ab4fa64b442c5d10d2644f3a5bc3db44035dc
```

> При первой установке APK напрямую из GitHub (минуя магазин приложений) Android может показать стандартное системное предупреждение «Неизвестный источник» / Google Play Protect для sideload-файлов. Все последующие автообновления внутри приложения проверяют совпадение этого же сертификата перед передачей APK системному установщику.

---

## Сборка из исходников и тесты

Требования: **JDK 17**, **Android SDK (compileSdk 36)**.

```bash
# Запустить все модульные тесты (оба flavor: github и play)
./gradlew :app:testGithubDebugUnitTest :app:testPlayDebugUnitTest

# Собрать debug APK
./gradlew :app:assembleGithubDebug :app:assemblePlayDebug
```

Для локальной релизной подписи создайте файл `keystore.properties` в корне проекта (он добавлен в `.gitignore` и никогда не попадает в git):

```properties
storeFile=/path/to/your-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Либо задайте переменные окружения `TOGETHER_KEYSTORE_PATH`, `TOGETHER_KEYSTORE_PASSWORD`, `TOGETHER_KEY_ALIAS`, `TOGETHER_KEY_PASSWORD` и запустите:

```bash
./gradlew :app:assembleGithubRelease :app:assemblePlayRelease
```

---

## Документация

- [Политика конфиденциальности (Privacy Policy)](docs/privacy-policy.md)
- [Архитектурная спецификация проекта](docs/superpowers/specs/2026-12-10-together-p2p-tor-design.md)
