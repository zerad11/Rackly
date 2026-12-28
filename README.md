# Rackly

Android-приложение для тех, кто держит свои серверы: мониторинг, терминал, файлы, VNC, Kubernetes и свои пульты с данными из Prometheus и любых API. Работает на Android 8+ без root. WireGuard и OpenVPN встроены в приложение, ставить их отдельно не нужно.

*An Android app to monitor and manage your Linux servers and Kubernetes clusters over SSH, with built-in WireGuard and OpenVPN. The UI is available in Russian and English.*

**Скачать:** [Rackly.apk](https://github.com/zerad11/Rackly/releases/latest/download/Rackly.apk). Дальше приложение обновляется само: Настройки → Обновления.

## Что умеет

**Серверы**
- Живая статистика: CPU с графиком, load, память, диски, сеть, топ процессов, пиры WireGuard.
- Терминал как в Termux: vim, htop, mc, tmux, дополнительные клавиши. Шорткаты папками, с переменными, обмен по QR.
- Сценарии: большие скрипты (диагностика, развёртывание) с выводом по шагам.
- Файлы по SFTP: поиск, автодополнение пути, правка конфигов, «Поделиться».
- VNC через SSH-туннель, с мини-окном и режимом «картинка в картинке».
- Списки Docker, systemd и Kubernetes с кнопками «рестарт», «логи», «стоп».
- Веб-панели (Grafana, Portainer…) через туннель, со скачиванием файлов.
- Команда сразу на нескольких серверах.

**Подключение**
- SSH по ключу (ed25519/rsa/ecdsa, OpenSSH или PuTTY) или паролю, проверка ключа хоста.
- Ключ можно создать прямо в приложении и прописать на сервер.
- **WireGuard внутри приложения** (wireguard-go + gVisor): несколько туннелей одновременно, через туннель идёт только трафик Rackly.
- **OpenVPN** (сборка ics-openvpn).
- «Сначала напрямую, потом через VPN»: дома приложение ходит по локальной сети, вне дома само поднимает туннель.

**Kubernetes**
- Свой kubeconfig, у каждого кластера может быть свой VPN.
- Поды открываются как маленькие серверы: терминал (exec), логи, файлы, сценарии, экран.
- Сортировка и фильтры, ноды, деплойменты, события, Helm-релизы, применение YAML с показом изменений.

**Пульт**
- Свои доски из блоков: таблицы, числа и графики из **Prometheus** (PromQL как в Grafana).
- Блоки из **любого HTTP API**, как плагин Infinity: JSON + JSONata, CSV, XML.
- Панели **Grafana** как есть, импортом из дашборда.
- Кнопки, которые запускают команды на серверах, и уведомления при выходе за порог.

**Хостинг и облака**
- Перезагрузка, жёсткий сброс, rescue и консоль через API, когда SSH уже не отвечает: Hetzner, DigitalOcean, Vultr, Timeweb, Yandex Cloud, VK Cloud, Selectel, любой OpenStack, Proxmox.

**Обслуживание**
- Обновления пакетов, логи и сертификаты сразу по всем серверам.
- Docker Compose, cron и systemd-таймеры, аудит безопасности, мастер настройки свежей Ubuntu.
- Mosh, проброс портов, подключение через бастион.

**Ещё**
- Фоновые уведомления: сервер недоступен, диск заполнен, служба упала, пир пропал.
- Виджет на главный экран.
- Вход по отпечатку, подтверждение опасных команд.
- Все ключи и пароли хранятся в файле, зашифрованном AES-256 ключом из Android Keystore.

## Claude и другие ассистенты

В ветке [`mcp`](https://github.com/zerad11/Rackly/tree/mcp/server/rackly-mcp) лежит **rackly-mcp** — небольшой сервер, который подключается к Claude как свой коннектор. После этого в обычном чате можно написать «проверь состояние серверов», и Claude выполнит команды сам. Есть режим только для чтения, журнал команд и вход по одноразовому коду. Архив для установки — в релизе `mcp-latest`.

## Сборка из исходников

Сборку делает GitHub Actions (`.github/workflows/build.yml`): OpenVPN и WireGuard собираются из исходников, затем APK.

Свой форк:
1. Создайте ключ подписи: `keytool -genkeypair -v -keystore rackly.jks -alias rackly -keyalg RSA -keysize 4096 -validity 36500`.
2. Добавьте секреты репозитория: `RACKLY_KEYSTORE` (`base64 -w0 rackly.jks`) и `RACKLY_KEY_PASSWORD`.
3. В `build.yml` замените отпечаток сертификата в шаге «Publish release» на свой: `keytool -list -v -keystore rackly.jks`, строка SHA256.
4. В `Updater.kt` замените `REPO` на свой репозиторий.

Без ключа APK собирается с отладочной подписью, а релиз не публикуется.

## Устройство

```
app/src/main/java/dev/rackly/
  ssh/        SSH, встроенный WireGuard (SOCKS к wgnet), OpenVPN, мониторинг соединений
  data/       серверы и настройки (шифрование), шорткаты, пульты
  k8s/        клиент Kubernetes API, exec/port-forward в поды
  pult/       Prometheus, HTTP API, JSONata
  vnc/        RFB-клиент
  ui/         экраны на Jetpack Compose
native/
  wgnet/      wireguard-go + gVisor netstack → .aar (gomobile)
  build-openvpn.sh, CMakeLists.txt — OpenVPN из ics-openvpn
server/rackly-mcp/ (ветка mcp) — коннектор для Claude
```

## Лицензия

Код Rackly распространяется под лицензией [MIT](LICENSE). Сторонние компоненты и их лицензии перечислены в [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Нативная часть OpenVPN распространяется под GPLv2.
