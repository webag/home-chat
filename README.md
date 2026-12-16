# Home Chat

Семейный чат на 6 человек: Android-приложение + облачная функция.

- **Сообщения, вход** — Firebase (Firestore + Auth, бесплатный план Spark).
- **Файлы и push** — Yandex Cloud: функция `api` (`cloud/`) и хранилище Object Storage, push через FCM.
- **Шеринг** из любых приложений через стандартное «Поделиться».

## Структура

```
android/   приложение (Kotlin, Jetpack Compose)
cloud/     функция Yandex Cloud и скрипт развёртывания
server/    правила Firestore, admin-скрипт и прежний сервер на VPS (для версий до 2.0)
```

## Секреты (не в репозитории)

| Файл | Где | Зачем |
|---|---|---|
| `android/homechat.jks`, `android/keystore.properties` | локально | подпись APK — **без них обновления не встанут поверх** |
| `*firebase-adminsdk*.json` | локально, в функции `api` и `/opt/home-chat/service-account.json` | admin-доступ к Firebase |
| `cloud/storage.json` | локально и в функции `api` | ключ доступа к хранилищу файлов |
| `server/members.json`, `PIN-коды.txt` | локально и на сервере | имена и PIN-коды |

`android/app/google-services.json` в репозитории: это публичный конфиг клиента, доступ закрыт правилами Firestore.

## Сборка APK

Нужны JDK 17 и Android SDK (platform 35, build-tools 34). В `android/local.properties` указать `sdk.dir`.

```bash
cd android
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

`versionCode` = число коммитов (`git rev-list --count HEAD`), поэтому растёт сам.

## Релиз и обновления

```bash
git tag v1.1 && git push origin v1.1
```

GitHub Actions ([release.yml](.github/workflows/release.yml)) соберёт подписанный APK и создаст релиз с `HomeChat.apk` и `version.json`.
Приложение при запуске проверяет `releases/latest/download/version.json` и предлагает обновиться (или вручную: меню → «Проверить обновления»).
Ссылка для первой установки: https://github.com/webag/home-chat/releases/latest/download/HomeChat.apk

Секреты репозитория (Settings → Secrets and variables → Actions):

| Секрет | Значение |
|---|---|
| `KEYSTORE_BASE64` | `android/homechat.jks` в base64 |
| `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` | из `android/keystore.properties` |

## Yandex Cloud

Каталог `home-chat`: функция `api`, хранилище `home-chat-files-ac7a27`, сервисный аккаунт `home-chat-files` (доступ только к хранилищу).
Утилита `yc` лежит в `.tools/yc`, вход — `yc init`.

```powershell
# выкатить изменения функции
powershell -ExecutionPolicy Bypass -File cloud\deploy.ps1
```

Адреса функции (`api`) и хранилища (`files`) лежат в `server.json`. Чтобы сменить их, новую версию приложения выпускать не нужно:
поправить файл, закоммитить и запушить в `main`, приложения подхватят адреса при следующем запуске.

Лимиты: 50 МБ на файл. Когда в хранилище набирается 850 МБ, самые старые вложения удаляются до 750 МБ. Больше 1 ГБ
(бесплатный объём) хранилище не примет.

## Админка

Запускается с компьютера, нужен Python с `firebase-admin` (есть в `.tools/venv`):

```powershell
$env:PYTHONUTF8 = "1"; $env:SA_PATH = (Get-Item *firebase-adminsdk*.json).FullName
.tools\venv\Scripts\python server\api\admin.py list                        # участники
.tools\venv\Scripts\python server\api\admin.py pin Марк 654321             # сменить PIN
.tools\venv\Scripts\python server\api\admin.py setup server\members.json   # завести/обновить участников
.tools\venv\Scripts\python server\api\admin.py rules server\firestore.rules
```

## Прежний сервер (VPS)

Нужен только приложениям старше 2.0; когда обновятся все, контейнеры чата можно остановить.
VPS `193.124.41.107`, папка `/opt/home-chat`, адрес — ключ `server` в `server.json`. На VPS есть и другие сервисы владельца, их не трогать.
