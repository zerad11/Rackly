#!/usr/bin/env bash
# Установка rackly-mcp на Ubuntu 22.04 / 24.04 / 26.04.
#   sudo ./install.sh                         # адрес вида 203-0-113-7.sslip.io по внешнему IP
#   sudo ./install.sh --domain mcp.example.com
#   sudo ./install.sh --no-caddy               # HTTPS настроите сами (nginx и т. п.)
# Повторный запуск обновляет программу и не трогает конфиг.
set -euo pipefail

DOMAIN=""
USE_CADDY=1
while [ $# -gt 0 ]; do
  case "$1" in
    --domain) DOMAIN="${2:-}"; shift 2 ;;
    --domain=*) DOMAIN="${1#*=}"; shift ;;
    --no-caddy) USE_CADDY=0; shift ;;
    -h|--help) sed -n '2,7p' "$0"; exit 0 ;;
    *) echo "Неизвестный параметр: $1" >&2; exit 2 ;;
  esac
done

[ "$(id -u)" -eq 0 ] || { echo "Запустите через sudo: sudo $0 $*" >&2; exit 1; }
HERE="$(cd "$(dirname "$0")" && pwd)"
case "$(uname -m)" in
  x86_64|amd64) ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) echo "Архитектура $(uname -m) не поддерживается" >&2; exit 1 ;;
esac
BIN_SRC="$HERE/rackly-mcp-linux-$ARCH"
[ -f "$BIN_SRC" ] || { echo "Нет файла $BIN_SRC — распакуйте архив целиком" >&2; exit 1; }

CONF_DIR=/etc/rackly-mcp
CONF=$CONF_DIR/config.json
STATE=/var/lib/rackly-mcp
step() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

# ---- Адрес ----
if [ -z "$DOMAIN" ] && [ -f "$CONF" ]; then
  DOMAIN="$(grep -oP '"public_url":\s*"https://\K[^"/]+' "$CONF" || true)"
fi
if [ -z "$DOMAIN" ]; then
  IP="$(curl -fsS4 --max-time 6 https://api.ipify.org 2>/dev/null || true)"
  if ! [[ "$IP" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    IP="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src") print $(i+1)}' || true)"
  fi
  [ -n "$IP" ] || { echo "Не удалось узнать внешний IP — укажите --domain" >&2; exit 1; }
  DOMAIN="${IP//./-}.sslip.io"
  echo "Домен не указан, будет использован $DOMAIN (sslip.io указывает на $IP)."
fi
URL="https://$DOMAIN"

# ---- Программа ----
step "Устанавливаю rackly-mcp"
install -m 0755 "$BIN_SRC" /usr/local/bin/rackly-mcp
/usr/local/bin/rackly-mcp version
install -d -m 0700 "$CONF_DIR" "$STATE"
if [ ! -f "$CONF" ]; then
  /usr/local/bin/rackly-mcp init -config "$CONF" -public-url "$URL"
else
  echo "Конфиг $CONF уже есть — оставляю как есть."
fi
if [ ! -f "$CONF_DIR/id_ed25519" ]; then
  ssh-keygen -q -t ed25519 -N "" -C "rackly-mcp@$(hostname)" -f "$CONF_DIR/id_ed25519"
fi
command -v ssh >/dev/null || apt-get install -y -q openssh-client

# ---- systemd ----
step "Служба systemd"
cat > /etc/systemd/system/rackly-mcp.service <<EOF
[Unit]
Description=Rackly MCP (коннектор Claude)
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=/usr/local/bin/rackly-mcp serve -config $CONF
Restart=on-failure
RestartSec=3
User=root
UMask=0077
NoNewPrivileges=yes

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable rackly-mcp >/dev/null 2>&1
systemctl restart rackly-mcp
sleep 1
systemctl is-active --quiet rackly-mcp || { journalctl -u rackly-mcp -n 30 --no-pager; echo "Служба не запустилась" >&2; exit 1; }
LISTEN="$(grep -oP '"listen":\s*"\K[^"]+' "$CONF" || echo 127.0.0.1:8765)"

# ---- HTTPS через Caddy ----
if [ "$USE_CADDY" = 1 ]; then
  step "HTTPS (Caddy + Let's Encrypt)"
  busy="$(ss -ltnpH '( sport = :80 or sport = :443 )' 2>/dev/null | grep -v caddy || true)"
  if [ -n "$busy" ]; then
    echo "Порты 80/443 уже заняты другой программой:"; echo "$busy"
    echo "Запустите установку с --no-caddy и проксируйте $URL на http://$LISTEN сами (см. README)." >&2
    exit 1
  fi
  if ! command -v caddy >/dev/null; then
    apt-get install -y -q debian-keyring debian-archive-keyring apt-transport-https curl gnupg >/dev/null
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' > /etc/apt/sources.list.d/caddy-stable.list
    chmod o+r /usr/share/keyrings/caddy-stable-archive-keyring.gpg /etc/apt/sources.list.d/caddy-stable.list
    apt-get update -q >/dev/null
    apt-get install -y -q caddy >/dev/null
  fi
  cat > /etc/caddy/rackly-mcp.caddy <<EOF
$DOMAIN {
	reverse_proxy $LISTEN
}
EOF
  CF=/etc/caddy/Caddyfile
  if [ -f "$CF" ] && grep -q '/usr/share/caddy' "$CF" && ! grep -q 'rackly-mcp.caddy' "$CF"; then
    cp "$CF" "$CF.bak"
    echo "import /etc/caddy/rackly-mcp.caddy" > "$CF"   # стандартная заглушка Caddy заменяется
  elif ! grep -qs 'rackly-mcp.caddy' "$CF"; then
    echo "import /etc/caddy/rackly-mcp.caddy" >> "$CF"
  fi
  caddy validate --config "$CF" --adapter caddyfile >/dev/null
  systemctl enable caddy >/dev/null 2>&1
  systemctl reload caddy 2>/dev/null || systemctl restart caddy
  if command -v ufw >/dev/null && ufw status 2>/dev/null | grep -q "Status: active"; then
    ufw allow 80/tcp >/dev/null; ufw allow 443/tcp >/dev/null
    echo "ufw: открыты порты 80 и 443"
  fi
  echo -n "Жду сертификат Let's Encrypt"
  ok=0
  for _ in $(seq 1 30); do
    if curl -fsS --max-time 5 "$URL/" >/dev/null 2>&1; then ok=1; break; fi
    echo -n "."; sleep 3
  done
  echo
  if [ "$ok" = 1 ]; then echo "HTTPS работает: $URL"
  else echo "Сертификат пока не получен. Проверьте, что порты 80 и 443 открыты снаружи (и в панели хостинга), затем: journalctl -u caddy -n 50"
  fi
fi

# ---- Итог ----
CODE="$(/usr/local/bin/rackly-mcp pair -config "$CONF" | grep -oE '[A-Z2-9]{4}-[A-Z2-9]{4}')"
cat <<EOF

========================================================================
 rackly-mcp установлен.

 1) В приложении Claude добавьте свой коннектор:
      Android: Настройки → Коннекторы → +    (или claude.ai → Plugins → Add → Add custom connector)
      Адрес:   $URL/mcp

 2) Откроется страница Rackly MCP — введите код:   $CODE
    (действует 10 минут; новый код: sudo rackly-mcp pair)

 3) Серверы: $CONF
    Сейчас доступна только эта машина и только чтение.
    Чтобы Claude мог ходить на другие серверы, добавьте на них ключ:
      $(cat $CONF_DIR/id_ed25519.pub)
    и пропишите их в конфиге (см. README), затем:
      sudo rackly-mcp check && sudo systemctl restart rackly-mcp

 Журнал команд: sudo rackly-mcp audit     Отключить Claude: sudo rackly-mcp revoke
========================================================================
EOF
