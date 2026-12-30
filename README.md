# Dimobox Bridge 1.4

**Android-приложение для игры и работы по локальной сети через интернет.** Встроенные Tailscale, ZeroTier и сеть, совместимая с Radmin VPN, работают без дополнительного VPN-слота. Для внешнего VPN можно выбрать Happ, INCY, v2RayTun или MantaRay.

**[Скачать APK 1.4 для Android 8.0+ (ARM64)](https://github.com/Dimobox-official/Dimobox-Bridge/releases/download/v1.4/DimoboxBridge-1.4-arm64.apk)** · [Что нового и контрольная сумма](https://github.com/Dimobox-official/Dimobox-Bridge/releases/tag/v1.4)

Версия 1.4 устанавливается рядом с [версией 1.3](https://github.com/Dimobox-official/Dimobox-Bridge/releases/tag/v1.3). У неё отдельный пакет `com.dimobox.bridge.local`, собственная подпись и свои настройки. При одновременной работе обеих версий задайте разные локальные порты.

> Оригинальный исходный код опубликован 14 декабря 2026 года. Программа независима от разработчиков перечисленных сервисов и клиентов. Названия упоминаются только для описания совместимости. Подробности в [LICENSE](LICENSE).

## Что умеет

- **Tailscale** — вход в свой tailnet (или по auth key), список устройств, доступ по адресам 100.x и именам устройств;
- **ZeroTier** — подключение к сети по Network ID, показывает ID узла для авторизации в панели сети;
- **Radmin VPN** — вход в сеть по названию и паролю, адреса 26.x;
- **проброс портов** — устройство из сети становится доступно на телефоне как `127.0.0.1:порт` (например, RVNC → `127.0.0.1:5900`, сервер игры, SSH);
- **SOCKS5-прокси** для Tailscale направляет адреса сети через мост, остальное — по маршрутам Android.
- **Выбор VPN-клиента** сохраняется на устройстве. Мост проверяет доступность VPN в сети Android по умолчанию для своего приложения.
- работа в фоне с уведомлением, журнал подключения.

## Требования

- Android 8.0 и новее, 64-битный процессор (arm64-v8a);
- аккаунт и сеть в нужном сервисе: Tailscale, ZeroTier или Radmin VPN;
- для связки с VPN — отдельно установленный и настроенный [Happ](https://play.google.com/store/apps/details?id=com.happproxy), [INCY](https://play.google.com/store/apps/details?id=llc.itdev.incy), [v2RayTun](https://play.google.com/store/apps/details?id=com.v2raytun.android) или [MantaRay](https://play.google.com/store/apps/details?id=com.mantaray.vpn).

## Установка

1. Установите `DimoboxBridge-1.4-arm64.apk`. Сохраните прежнюю версию, если она нужна.
2. Откройте приложение и разрешите уведомления и работу в фоне. На Xiaomi/POCO (HyperOS/MIUI) ещё включите «Автозапуск», иначе система усыпит мост.
3. Выберите встроенную сеть. Если нужен VPN, включите «Ждать VPN перед запуском», выберите клиент и нажмите «Подключить». Включите VPN в открывшемся клиенте и вернитесь в мост в течение двух минут. Ожидание можно отменить.
4. Если системный VPN уже активен для моста, он будет использован сразу. Чтобы сменить соединение, откройте нужный клиент вручную. Индикатор показывает доступность VPN, определить его владельца по этому признаку нельзя.

Проверка VPN действует при запуске. За маршруты, исключения приложений и поведение при разрыве отвечает Android и сам VPN-клиент. Мост не блокирует трафик при потере VPN. Проверьте, что Dimobox Bridge 1.4 не исключён из VPN.

## Если что-то не работает

Пишите в Telegram-канал [@dimobox_official](https://t.me/dimobox_official). Приложение пока в бета-версии, баги возможны.

---

## English

**Play and work over a LAN through the internet, on Android.** Tailscale, ZeroTier and a Radmin VPN–compatible network are built in and run without taking the VPN slot. Select Happ, INCY, v2RayTun or MantaRay as an external VPN launcher. Devices in your network are reached through local ports (`127.0.0.1:port`) and an optional SOCKS5 proxy.

[Download version 1.4](https://github.com/Dimobox-official/Dimobox-Bridge/releases/tag/v1.4) for Android 8.0+ (arm64). It installs alongside 1.3 and keeps its settings separate. The VPN check applies at startup. Android and the VPN client control routing and handling of disconnects. See [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt).

---

## Автор / author: **Dimobox**

- 📢 Telegram: [t.me/dimobox_official](https://t.me/dimobox_official)
- ▶️ YouTube: [@dimoboxtutorials](https://youtube.com/@dimoboxtutorials)
- ❤️ Поддержать на Boosty / support: [boosty.to/dimobox](https://boosty.to/dimobox)

## Сборка из исходников / Build from source

1. Получите зависимости из точных коммитов: git submodule update --init --recursive.
2. Установите JDK 17, Android SDK 34, NDK 27.2.12479018 и CMake 3.22.1. Настройте ANDROID_HOME, добавьте папку bin вашего JDK в PATH и установите Go 1.27.3.
3. Установите Go Mobile командами go install golang.org/x/mobile/cmd/gomobile@v0.0.0-20261210021432-8278c22f72ca и go install golang.org/x/mobile/cmd/gobind@v0.0.0-20261210021432-8278c22f72ca. Добавьте Go bin в PATH.
4. Создайте app/libs. Из каталога tsbridge выполните `gomobile bind -trimpath -ldflags="-extldflags=-Wl,-z,max-page-size=16384" -target=android/arm64 -androidapi 26 -o ../app/libs/tsbridge.aar .` Затем из корня проекта запустите `.\gradlew.bat assembleDebug`.
5. Для тестов выполните `go test ./...` из tsbridge и `.\gradlew.bat testReleaseUnitTest` из корня. Локальный тест `go test -run '^$' -bench BenchmarkStreamCopy -benchmem` сравнивает копирование данных в памяти. Он не измеряет скорость внешнего VPN.
6. Для подписанной сборки укажите файл настроек ключа командой `.\gradlew.bat assembleRelease "-PbridgeKeystoreProperties=C:\путь\keystore.properties"`. В нём нужны storeFile (полный путь с прямыми слешами), storePassword, keyAlias и keyPassword. Без этого аргумента используется keystore.properties в корне, а при его отсутствии — отладочная подпись. Для следующих обновлений сохраните ключ и настройки вне репозитория.

Библиотека ZeroTier поставляется из закреплённого upstream-репозитория, где находится её лицензия. Условия OpenRad находятся в [OPENRAD-LICENSE.txt](OPENRAD-LICENSE.txt). Другие уведомления включены в [файл лицензий приложения](app/src/main/assets/licenses.txt). [Авторство / Attribution](CONTRIBUTING.md).
