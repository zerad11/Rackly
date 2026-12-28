package dev.rackly.data

/** Стартовый набор сценариев — большие скрипты. Можно править, удалять и делиться через QR. */
fun scenarioExamples(): List<Shortcut> = listOf(
    Shortcut(
        name = "Диагностика", children = listOf(
            Shortcut(name = "Полная диагностика сервера", command = DIAG),
            Shortcut(name = "Диски и inode", command = DISKS),
            Shortcut(name = "Сеть: порты и соединения", command = NET),
        )
    ),
    Shortcut(
        name = "Kubernetes", children = listOf(
            Shortcut(name = "Диагностика пода", command = POD_DIAG),
            Shortcut(name = "Поднять VNC в поде", command = POD_VNC, confirm = true),
        )
    ),
    Shortcut(
        name = "Обслуживание", children = listOf(
            Shortcut(name = "Обновить систему (apt)", command = APT, sudo = true, confirm = true),
            Shortcut(name = "Почистить Docker", command = DOCKER_PRUNE, confirm = true),
        )
    ),
)

private val DIAG = """
#!/bin/bash
# Полная диагностика: система, нагрузка, память, диски, сервисы, ошибки, сеть, контейнеры
h() { printf '\n===== %s =====\n' "${'$'}1"; }

h "Система"
hostnamectl 2>/dev/null || uname -a
echo "Аптайм: ${'$'}(uptime -p)"

h "Нагрузка и CPU"
cat /proc/loadavg
nproc
top -bn1 | head -15

h "Память"
free -h

h "Диски"
df -hT -x tmpfs -x devtmpfs -x squashfs -x overlay

h "Сервисы с ошибкой"
systemctl --failed --no-pager

h "Ошибки журнала за час"
journalctl -p err --since "1 hour ago" --no-pager 2>/dev/null | tail -30

h "Слушающие порты"
ss -tulpn 2>/dev/null | head -40

h "Контейнеры"
command -v docker >/dev/null && docker ps -a --format 'table {{.Names}}\t{{.Status}}' 2>/dev/null || echo "docker не установлен или нет прав"

h "WireGuard"
command -v wg >/dev/null && (wg show 2>/dev/null || sudo -n wg show 2>/dev/null) || echo "wg не установлен"

echo
echo "Готово."
""".trimIndent()

private val DISKS = """
#!/bin/bash
echo "== Место =="
df -hT -x tmpfs -x devtmpfs -x squashfs -x overlay
echo
echo "== Inode =="
df -i -x tmpfs -x devtmpfs -x squashfs -x overlay
echo
echo "== Самые большие папки в /var =="
du -xh /var 2>/dev/null | sort -rh | head -15
echo
echo "== Логи journald =="
journalctl --disk-usage 2>/dev/null
""".trimIndent()

private val NET = """
#!/bin/bash
echo "== Адреса =="
ip -br addr
echo
echo "== Маршруты =="
ip route
echo
echo "== Слушающие порты =="
ss -tulpn 2>/dev/null
echo
echo "== Установленные соединения (топ по адресам) =="
ss -tn state established 2>/dev/null | awk 'NR>1{split(${'$'}4,a,":"); print a[1]}' | sort | uniq -c | sort -rn | head -15
""".trimIndent()

private val POD_DIAG = """
#!/bin/bash
NS={{namespace}}
POD={{pod}}
K=kubectl; command -v kubectl >/dev/null || K="k3s kubectl"
echo "== Под =="
${'$'}K -n "${'$'}NS" get pod "${'$'}POD" -o wide
echo
echo "== События =="
${'$'}K -n "${'$'}NS" get events --field-selector involvedObject.name="${'$'}POD" --sort-by=.lastTimestamp | tail -20
echo
echo "== Describe (конец) =="
${'$'}K -n "${'$'}NS" describe pod "${'$'}POD" | tail -40
echo
echo "== Логи (последние 50) =="
${'$'}K -n "${'$'}NS" logs "${'$'}POD" --all-containers --tail=50
echo
echo "== Предыдущий запуск (если падал) =="
${'$'}K -n "${'$'}NS" logs "${'$'}POD" --all-containers --previous --tail=30 2>/dev/null || echo "нет"
""".trimIndent()

private val POD_VNC = """
#!/bin/bash
# Поднимает виртуальный рабочий стол (Xvfb + x11vnc) внутри пода и пробрасывает VNC на сервер.
# Потом в Rackly: настройки сервера → порт VNC = {{порт на сервере}} → вкладка «Экран».
NS={{namespace}}
POD={{pod}}
PORT={{порт на сервере}}
K=kubectl; command -v kubectl >/dev/null || K="k3s kubectl"

echo "== Ставлю Xvfb и x11vnc в под (если нет) =="
${'$'}K -n "${'$'}NS" exec "${'$'}POD" -- sh -c '
  command -v x11vnc >/dev/null && command -v Xvfb >/dev/null && exit 0
  if command -v apt-get >/dev/null; then apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq xvfb x11vnc >/dev/null
  elif command -v apk >/dev/null; then apk add --no-cache xvfb x11vnc >/dev/null
  else echo "Неизвестный менеджер пакетов"; exit 1; fi'

echo "== Запускаю рабочий стол :1 и VNC на 5900 в поде =="
${'$'}K -n "${'$'}NS" exec "${'$'}POD" -- sh -c '
  pgrep Xvfb >/dev/null || (nohup Xvfb :1 -screen 0 1280x800x24 >/tmp/xvfb.log 2>&1 &)
  sleep 1
  pgrep x11vnc >/dev/null || (DISPLAY=:1 nohup x11vnc -display :1 -forever -shared -nopw -rfbport 5900 >/tmp/x11vnc.log 2>&1 &)
  sleep 1; pgrep -a x11vnc'

echo "== Пробрасываю 127.0.0.1:${'$'}PORT сервера → под:5900 =="
pkill -f "port-forward.*${'$'}POD.*${'$'}PORT:5900" 2>/dev/null
nohup setsid ${'$'}K -n "${'$'}NS" port-forward "pod/${'$'}POD" "${'$'}PORT:5900" --address 127.0.0.1 >/tmp/rackly-pf-${'$'}PORT.log 2>&1 &
sleep 2
ss -tln | grep -q ":${'$'}PORT " && echo "Готово: VNC пода на 127.0.0.1:${'$'}PORT сервера." || { echo "Проброс не поднялся:"; cat /tmp/rackly-pf-${'$'}PORT.log; }
""".trimIndent()

private val APT = """
#!/bin/bash
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get -y upgrade
apt-get -y autoremove
[ -f /var/run/reboot-required ] && echo "⚠ Нужна перезагрузка" || echo "Перезагрузка не нужна"
""".trimIndent()

private val DOCKER_PRUNE = """
#!/bin/bash
D=docker; docker ps -q >/dev/null 2>&1 || D="sudo -n docker"
echo "== До =="
${'$'}D system df
${'$'}D system prune -af --volumes=false
echo "== После =="
${'$'}D system df
""".trimIndent()
