# rackly-mcp — коннектор Claude для ваших серверов

Маленькая программа для сервера. Вы добавляете её в приложение Claude как свой коннектор и пишете в обычном чате: «проверь состояние master», «почему упал nginx на worker 3», «сколько места на дисках везде». Claude сам выполняет нужные команды на серверах, читает вывод и отвечает. Работает по подписке Claude, ключ API не нужен.

```
Claude (телефон/веб) ──► облако Anthropic ──HTTPS──► ваш сервер: Caddy ──► rackly-mcp ──► эта машина
                                                                                   └──ssh──► другие серверы
```

## Что умеет Claude через коннектор

| Инструмент | Что делает | Подтверждение |
|---|---|---|
| `list_servers` | список серверов и их режим | не нужно |
| `server_status` | uptime, память, диски, упавшие службы, топ процессов, Docker, WireGuard, ошибки журнала (можно `all` — все серверы) | не нужно |
| `run_readonly` | читающие команды: `df`, `journalctl`, `systemctl status`, `docker ps/logs`, `kubectl get/describe/logs`, `ss`, `curl` GET… | можно разрешить «всегда» |
| `run_command` | любая команда (перезапуск служб, правка файлов, установка пакетов) — только на серверах с `"mode": "full"` | лучше спрашивать каждый раз |

`run_readonly` пропускает только известные читающие команды и конвейеры (`|`) между ними. Запрещены `;`, `&&`, `>`, `$(…)`, `rm`, `systemctl restart`, `kubectl delete`, `-f/--follow` и чтение файлов с ключами и паролями (`.ssh`, `/etc/wireguard`, `.kube`, `.env`, секреты Kubernetes…). Если команда не прошла, Claude может предложить `run_command`, а вы решаете, разрешать ли.

## Установка

Нужен сервер с внешним IP, на котором открыты порты 80 и 443 (для HTTPS-сертификата). Подойдёт Ubuntu 22.04, 24.04 или 26.04.

1. Скачайте `rackly-mcp.tar.gz` из релиза **mcp-latest**: github.com/zerad11/Rackly/releases/tag/mcp-latest
2. Загрузите его на сервер. Например, в Rackly: вкладка «Файлы» → загрузить, в папку `/root`.
3. В терминале на сервере выполните:

```bash
cd /root && tar xzf rackly-mcp.tar.gz && sudo ./rackly-mcp/install.sh
```

Если есть свой домен, направьте его A-записью на сервер и укажите его: `sudo ./rackly-mcp/install.sh --domain mcp.example.com`. Без домена будет адрес вида `203-0-113-7.sslip.io`: сервис sslip.io просто указывает на ваш IP.

Скрипт:
- ставит программу в `/usr/local/bin`;
- создаёт конфиг `/etc/rackly-mcp/config.json` и службу `rackly-mcp`;
- ставит Caddy, который сам получает сертификат Let's Encrypt;
- в конце показывает адрес коннектора и код подключения.

Повторный запуск обновляет программу и не трогает конфиг.

## Подключение в Claude

1. Добавьте свой коннектор: на Android — **Настройки → Коннекторы → +**, в вебе — **claude.ai → Plugins → Add → Add custom connector**. Адрес: `https://ваш-домен/mcp`.
2. Откроется страница «Rackly MCP». Введите код, который показал установщик. Новый код можно получить в любой момент: `sudo rackly-mcp pair` (действует 10 минут, один раз).
3. В настройках коннектора в Claude можно выбрать, какие инструменты выполнять без вопросов. Разумный вариант: `run_readonly` и `server_status` — всегда, `run_command` — спрашивать.

Коннектор добавляется к аккаунту, поэтому он появится и в приложении на телефоне, и в вебе.

## Серверы

По умолчанию доступна только машина, где стоит rackly-mcp, и только в режиме чтения. Конфиг правится так: `sudo nano /etc/rackly-mcp/config.json`.

```json
"servers": [
  { "name": "master",   "description": "k8s control plane", "local": true, "mode": "full" },
  { "name": "worker-3", "ssh": "root@10.8.0.3", "key": "/etc/rackly-mcp/id_ed25519" },
  { "name": "backup",   "ssh": "admin@10.8.0.4", "port": 22, "key": "/etc/rackly-mcp/id_ed25519", "mode": "readonly" }
]
```

- `local: true` — команды выполняются на этой машине.
- `ssh` — пользователь и адрес. Адрес должен быть доступен **с этой машины**: если серверы видны друг другу по WireGuard, укажите адрес внутри туннеля.
- `key` — ключ, который создал установщик. Его публичную часть добавьте на целевой сервер: `cat /etc/rackly-mcp/id_ed25519.pub`, затем строку — в `~/.ssh/authorized_keys` нужного пользователя.
- `mode` — `readonly` (по умолчанию) или `full`.

После правки:

```bash
sudo rackly-mcp check              # проверит доступ к каждому серверу
sudo systemctl restart rackly-mcp
```

## Безопасность

- **Вход.** Подключить коннектор можно только с одноразовым кодом из `rackly-mcp pair`, который виден лишь тому, кто зашёл на сервер. После 5 неверных попыток код сгорает. Дальше Claude использует токены OAuth: доступ живёт 1 час, токен обновления — 30 дней, со сменой при каждом обновлении.
- **Откуда пускают.** Запросы к `/mcp` принимаются только с адресов Anthropic (`160.79.104.0/21`, поле `allow_cidrs`). Если хотите подключаться ещё и из Claude Code со своего компьютера, добавьте свой IP в `allow_cidrs` или очистите список.
- **Отключить Claude полностью:** `sudo rackly-mcp revoke`. Все токены удаляются, подключиться снова можно только с новым кодом.
- **Журнал всех команд:** `sudo rackly-mcp audit` (файл `/var/lib/rackly-mcp/audit.log`).
- **От какого пользователя.** Служба работает от root, как и ваш обычный вход на серверы. В режиме `full` Claude может всё, что может root, поэтому включайте `full` только там, где это нужно, и держите `run_command` на подтверждении.

## Если у вас уже есть nginx на 80/443

Установите с `--no-caddy` и проксируйте домен на `http://127.0.0.1:8765`:

```nginx
location / {
    proxy_pass http://127.0.0.1:8765;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;
}
```

## Команды

| Команда | Что делает |
|---|---|
| `rackly-mcp pair` | код подключения для Claude |
| `rackly-mcp check` | проверка конфига и доступа к серверам |
| `rackly-mcp status` | сколько клиентов подключено |
| `rackly-mcp audit -n 50` | последние команды |
| `rackly-mcp revoke` | отключить все подключения |
| `journalctl -u rackly-mcp -f` | лог службы |

## Если не подключается

- **«Couldn't reach the MCP server»**: откройте `https://ваш-домен/` в браузере. Должно показать «rackly-mcp …». Если не открывается, значит закрыты порты 80/443 (проверьте фаервол хостинга) или сертификат не получен: `journalctl -u caddy -n 50`.
- **Страница входа пишет «Неизвестный клиент»**: удалите коннектор в Claude и добавьте снова.
- **В логе `отказ: … не в allow_cidrs`**: запрос пришёл не с адресов Anthropic. Если это ваш Claude Code, добавьте свой IP в `allow_cidrs`.
- **`ssh не смог подключиться`**: выполните `sudo rackly-mcp check`, затем `sudo ssh -i /etc/rackly-mcp/id_ed25519 user@host` и посмотрите, что ответит сервер.

## Удаление

```bash
sudo systemctl disable --now rackly-mcp
sudo rm -rf /usr/local/bin/rackly-mcp /etc/rackly-mcp /var/lib/rackly-mcp /etc/systemd/system/rackly-mcp.service /etc/caddy/rackly-mcp.caddy
sudo sed -i '/rackly-mcp.caddy/d' /etc/caddy/Caddyfile && sudo systemctl reload caddy
```
