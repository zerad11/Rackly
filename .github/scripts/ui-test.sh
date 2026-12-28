#!/bin/bash
# Прогон по экранам на демо-сервере со скриншотами (кладутся в screens/)
mkdir -p screens
shot() { adb exec-out screencap -p > "screens/$1.png"; echo "shot $1"; }
probe() {
  PID=$(adb shell pidof dev.rackly | tr -d '\r')
  adb forward tcp:9333 localabstract:webview_devtools_remote_$PID >/dev/null 2>&1
  PROBE=$(timeout 30 node .github/scripts/term-probe.js 9333 "screens/cdp-$2.png" 2>&1 | tr '\n' ' ')
  VIEW=$(adb shell dumpsys activity top | grep -m1 "android.webkit.WebView" | sed 's/^ *//')
  echo "probe $1: $PROBE"; echo "view $1: $VIEW"
  echo "::notice title=Терминал $1::$PROBE ### $VIEW"
}
tap() { python3 .github/scripts/tap.py "$1" "${3:-0}" || echo "::warning title=UI-тест::не найдено «$1»"; sleep "${2:-2}"; }

adb shell am force-stop dev.rackly
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null
sleep 5; shot 01-home
tap "Попробовать на демо-сервере" 6; shot 02-monitor
tap "Терминал" 6 -1; shot 03-terminal
probe "открыт" 03
tap "Нажмите сюда" 2
adb shell input text "ls"; sleep 1; shot 04-typed
adb shell input keyevent 66; sleep 3; shot 05-enter
adb shell input text "uptime"; adb shell input keyevent 66; sleep 3; shot 06-uptime
adb shell dumpsys webviewupdate | grep -i "current webview package" | head -2
probe "после ввода" 06
echo "$PROBE" | grep -q '"dom":""' && echo "$PROBE" | grep -q '"canvas":"нет"' && echo "::error title=Терминал::текст не отрисован"
echo "$PROBE" | grep -q 'uuptiimime' && echo "::error title=Терминал::символы дублируются"
echo "$PROBE" | grep -q 'demo@demo-node-1:~\$ uptime' && echo "::notice title=Терминал::ввод и вывод в порядке"
adb shell input keyevent 4; sleep 1
tap "Сценарии" 4 -1; shot 07-scenarios
tap "Файлы" 5 -1; shot 08-files
tap "Сервисы" 6 -1; shot 09-services
tap "Экран" 3 -1
tap "Подключить VNC" 6; shot 10-vnc
tap "Клавиши" 3; shot 11-vnc-keys
adb shell input keyevent 3; sleep 4; shot 12-pip
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null; sleep 3
# Kubernetes: демо-кластер и под
adb shell am force-stop dev.rackly
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null; sleep 4
tap "Kubernetes" 3
tap "Попробовать на демо-кластере" 6; shot 13-cluster
tap "⇅" 2; tap "По CPU" 3; shot 14-cluster-cpu
tap "web-7d4b9c8f6-x2lkq" 5; shot 15-pod-overview
tap "Терминал" 6 -1; shot 16-pod-terminal
tap "Логи" 5 -1; shot 17-pod-logs
tap "Файлы" 5 -1; shot 18-pod-files
tap "Назад" 3
tap "Деплойменты" 4; shot 19-deployments
tap "Ноды" 4; shot 20-nodes
CRASH=$(adb logcat -d -b crash 2>&1 | grep -v "^---" | head -20 | tr '\n' ' ')
[ -n "$CRASH" ] && echo "::error title=UI-тест: падение::$CRASH" || echo "::notice title=UI-тест::прошёл без падений"
# Веб-панель: скачивание CSV (как в Grafana — через blob-ссылку)
adb shell am force-stop dev.rackly
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null; sleep 4
tap "Демо-сервер" 5
tap "Экран" 3 -1
tap "Веб-панели" 3
tap "Добавить панель" 3
tap "Grafana" 2
tap "Сохранить" 3
tap "Grafana" 5; shot 20b-panel
pprobe() {
  PID=$(adb shell pidof dev.rackly | tr -d '\r')
  adb forward tcp:9334 localabstract:webview_devtools_remote_$PID >/dev/null 2>&1
  echo "pages $1: $(timeout 20 node .github/scripts/page-probe.js 9334 2>&1 | tr '\n' ' ' | cut -c1-900)"
  echo "view $1: $(adb shell dumpsys activity top | grep -m1 'android.webkit.WebView' | sed 's/^ *//' | cut -c1-200)"
}
pprobe "до"
adb logcat -c
# Кнопка ниже видимой части панели — нажимаем её изнутри страницы
PID=$(adb shell pidof dev.rackly | tr -d '\r')
adb forward tcp:9334 localabstract:webview_devtools_remote_$PID >/dev/null 2>&1
timeout 20 node .github/scripts/page-probe.js 9334 "document.querySelector('button').click()" >/dev/null 2>&1
sleep 3; shot 21-download
if python3 .github/scripts/tap.py "Файл скачан" >/dev/null 2>&1; then echo "::notice title=Скачивание::окно «Файл скачан» появилось"; else echo "::error title=Скачивание::окно «Файл скачан» не появилось"; fi
sleep 3; shot 22-download-later
echo "logcat: $(adb logcat -d | grep -iE 'rackly-dl|CONSOLE|Не удалось' | tail -8 | tr '\n' ' ' | cut -c1-900)"
echo "::notice title=Скачивание::$(adb logcat -d | grep -iE 'rackly-dl|CONSOLE' | tail -5 | tr '\n' ' ' | cut -c1-600)"
# Пульт: демо-пульт с таблицей, графиком, плитками и кнопкой
adb shell am force-stop dev.rackly
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null; sleep 4
tap "Пульт" 3 -1
tap "Попробовать на демо-пульте" 6; shot 23-pult
adb shell input swipe 160 500 160 150 400; sleep 2; shot 24-pult-scrolled
adb shell input swipe 160 500 160 100 400; sleep 1
tap "Запустить" 8; shot 25-pult-button
# WireGuard внутри приложения: настоящий сервер на машине CI (10.0.2.2:51900), SSH внутри туннеля
hidekb() { adb shell dumpsys input_method | grep -q "mInputShown=true" && adb shell input keyevent 4; sleep 1; }
typein() { adb shell input text "$1"; sleep 0.5; }
adb shell am force-stop dev.rackly
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null; sleep 5
# Плавающая кнопка иногда не попадает в дамп экрана — тогда жмём по её месту (экран эмулятора 320×640)
python3 .github/scripts/tap.py "Добавить" >/dev/null 2>&1 || adb shell input tap 234 516; sleep 3
tap "Название" 1; typein "WG-test"; hidekb
tap "Адрес" 1; typein "10.9.0.1"; hidekb
tap "Пользователь" 1; typein "test"; hidekb
adb shell input swipe 160 500 160 250 300; sleep 1
tap "Пароль SSH" 1; typein "rackly"; hidekb
# Ищем поле WireGuard маленькими шагами прокрутки (крупный шаг проскакивает его)
findtap() {
  for i in 1 2 3 4 5 6 7 8; do
    python3 .github/scripts/tap.py "$1" >/dev/null 2>&1 && { sleep 1; return 0; }
    adb shell input swipe 160 420 160 300 400; sleep 0.7
  done
  for i in 1 2 3 4 5 6; do
    python3 .github/scripts/tap.py "$1" >/dev/null 2>&1 && { sleep 1; return 0; }
    adb shell input swipe 160 300 160 420 400; sleep 0.7
  done
  echo "::warning title=UI-тест::не найдено «$1»"; return 1
}
findtap "Конфиг клиента"
for line in "[Interface]" "PrivateKey=QIVMCh4okK5DyBedjhWCxIk+LVEBz9ex3Tdrr7nECHk=" "Address=10.9.0.2/32" "[Peer]" \
            "PublicKey=DM421+qY+lLcZSqqebV2O3kUharEBUr4cEhS1fvYG2E=" "Endpoint=10.0.2.2:51900" "AllowedIPs=10.9.0.0/24"; do
  typein "$line"; adb shell input keyevent 66
done
hidekb; shot 26-wg-form
findtap "Проверить подключение"; sleep 15
adb shell input swipe 160 500 160 250 300; sleep 1; shot 27-wg-check
echo "::notice title=Проверка WireGuard::$(python3 .github/scripts/texts.py '' | tr '|' '\n' | grep -E '✓|✗|WireGuard|напрямую|через' | tail -4 | tr '\n' ' ')"
findtap "Сохранить"; sleep 3
tap "WG-test" 15; shot 28-wg-dashboard
if python3 .github/scripts/tap.py "Ubuntu" >/dev/null 2>&1; then echo "::notice title=WireGuard::дашборд сервера через WireGuard открылся (видно Ubuntu)"; else echo "::error title=WireGuard::дашборд через WireGuard не открылся"; fi
echo "::notice title=WG-журнал::$(adb logcat -d | grep -iE 'WireGuard|wgnet|socks' | tail -5 | cut -c1-160 | tr '\n' ' ')"
