# Atlas

Atlas синхронизирует разведанные чанки Xaero World Map и дальние секции Voxy. Мод работает только на сервере `bolt.shoker.su`.

[Скачать JAR](https://github.com/notChai69/Atlas/releases) · [Telegram](https://t.me/vibechai_bot?start=atlas)

**Minecraft 26.3 · Fabric · Java 25**

Положите JAR в папку `mods` профиля с Fabric API и Xaero World Map 1.47.2 и/или Voxy 0.2.20-beta. Просмотр общей карты доступен после установки. Для отправки своих чанков аккаунт Minecraft должен получить одобрение через бота.

С JourneyMap 6 Atlas работает только на просмотр: общая карта поверхности рисуется в JourneyMap его собственными цветами, свои чанки не отправляются и заявка на доступ не подаётся.

В настройках `/atlas` можно включить прокси для API карты. Поддерживаются `host:port`, `host:port:user:pass` и URL с `http://`, `https://` или `socks5://`. Если свой прокси не задан, запросы идут через встроенный прокси Atlas.

Исходники клиента находятся в `src`, код реле в `server`.
