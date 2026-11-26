# Dimobox Bridge

**Android-приложение для игры и работы по локальной сети через интернет.** Внутри уже есть Tailscale, ZeroTier и сеть, совместимая с Radmin VPN, и всё это работает без отдельного VPN-слота. Поэтому мост можно включить вместе с VPN-клиентом Happ: Happ держит VPN, а Dimobox Bridge поднимает «локалку» поверх него.

**[⬇ Скачать последнюю версию](../../releases/latest)** (файл `DimoboxBridge-<версия>.apk`)

> Приложение бесплатное, исходный код закрыт. На GitHub выкладываются только готовые APK.
> Независимая программа: не связана с Tailscale Inc., ZeroTier Inc., Famatech (Radmin VPN) и разработчиками Happ и не одобрена ими. Названия упоминаются только для описания совместимости. Подробности в [LICENSE.txt](LICENSE.txt).

## Что умеет

- **Tailscale** — вход в свой tailnet (или по auth key), список устройств, доступ по адресам 100.x и именам устройств;
- **ZeroTier** — подключение к сети по Network ID, показывает ID узла для авторизации в панели сети;
- **Radmin VPN** — вход в сеть по названию и паролю, адреса 26.x;
- **проброс портов** — устройство из сети становится доступно на телефоне как `127.0.0.1:порт` (например, RVNC → `127.0.0.1:5900`, сервер игры, SSH);
- **SOCKS5-прокси** для Tailscale — для браузера, Telegram, Termux; адреса сети идут через мост, остальное через Happ;
- **Happ** по желанию: если включён, весь трафик моста идёт через его VPN;
- работа в фоне с уведомлением, журнал подключения.

## Требования

- Android 8.0 и новее, 64-битный процессор (arm64-v8a);
- аккаунт и сеть в нужном сервисе: Tailscale, ZeroTier или Radmin VPN;
- для связки с VPN — приложение Happ (необязательно).

## Установка

1. Скачайте `DimoboxBridge-<версия>.apk` из [Releases](../../releases/latest) и установите (разрешите установку из этого источника).
2. Откройте приложение и разрешите уведомления и работу в фоне. На Xiaomi/POCO (HyperOS/MIUI) ещё включите «Автозапуск», иначе система усыпит мост.
3. Выберите сеть (Tailscale / ZeroTier / Radmin), войдите и нажмите большую кнопку.

Новая версия ставится поверх старой, настройки сохраняются.

## Если что-то не работает

Пишите в Telegram-канал [@dimobox_official](https://t.me/dimobox_official). Приложение пока в бета-версии, баги возможны.

---

## English

**Play and work over a LAN through the internet, on Android.** Tailscale, ZeroTier and a Radmin VPN–compatible network are built in and run without taking the VPN slot, so the bridge works together with the Happ VPN client. Devices in your network are reached through local ports (`127.0.0.1:port`) and an optional SOCKS5 proxy.

Download the latest `DimoboxBridge-<version>.apk` from [Releases](../../releases/latest). Requires Android 8.0+ (arm64). Free, closed source; only APKs are published here. Not affiliated with Tailscale Inc., ZeroTier Inc., Famatech or the Happ developers. See [LICENSE.txt](LICENSE.txt) and [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt).

---

## Автор / author: **Dimobox**

- 📢 Telegram: [t.me/dimobox_official](https://t.me/dimobox_official)
- ▶️ YouTube: [@dimoboxtutorials](https://youtube.com/@dimoboxtutorials)
- ❤️ Поддержать на Boosty / support: [boosty.to/dimobox](https://boosty.to/dimobox)
