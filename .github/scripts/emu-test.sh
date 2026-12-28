#!/bin/bash
# Ставит Rackly.apk на эмулятор и пишет результат в аннотации сборки.

# Русская локаль: UI-тест ищет элементы по русским подписям (по умолчанию язык приложения — как в системе)
if [ "$(adb shell getprop persist.sys.locale | tr -d '\r')" != "ru-RU" ]; then
  adb root >/dev/null 2>&1; sleep 3
  adb shell setprop persist.sys.locale ru-RU
  adb shell setprop ctl.restart zygote
  sleep 5
  for i in $(seq 1 90); do adb shell pm path android >/dev/null 2>&1 && break; sleep 2; done
  sleep 10
  echo "::notice title=Локаль::$(adb shell getprop persist.sys.locale | tr -d '\r')"
fi
R=$(timeout 120 adb install -r Rackly.apk 2>&1 | tr '\n' ' ')
echo "::notice title=Установка::$R"
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null 2>&1
sleep 10
C=$(adb logcat -d -b crash 2>&1 | tail -40 | tr '\n' ' ')
echo "::notice title=Падения::${C:-нет}"
if adb shell pidof dev.rackly >/dev/null 2>&1; then
  echo "::notice title=Запуск::приложение запущено и работает"
else
  echo "::warning title=Запуск::процесс не найден"
fi

# Прогон по экранам со скриншотами
adb logcat -b crash -c
timeout 720 bash .github/scripts/ui-test.sh

# OpenVPN: запускается ли нативный бинарник на Android
APKDIR=$(dirname "$(adb shell pm path dev.rackly | head -1 | sed 's/^package://' | tr -d '\r')")
V=$(timeout 20 adb shell "cd $APKDIR/lib/x86_64 2>/dev/null && LD_LIBRARY_PATH=. ./libovpnexec.so --version" 2>&1 | head -2 | tr '\n' ' ')
if echo "$V" | grep -q "OpenVPN"; then
  echo "::notice title=OpenVPN::$V"
else
  echo "::warning title=OpenVPN::бинарник не запустился: $V"
fi

# «Обезьяний» тест: случайные касания, жесты и ввод по всему приложению
adb logcat -b crash -c
timeout 240 adb shell monkey -p dev.rackly --pct-syskeys 0 --pct-appswitch 0 --throttle 60 -s 7 1500 >/dev/null 2>&1
adb shell pkill -f com.android.commands.monkey >/dev/null 2>&1 || true
M=$(adb logcat -d -b crash 2>&1 | grep -v "^---" | head -30 | tr '\n' ' ')
if [ -n "$M" ]; then
  echo "::error title=Monkey: падение::$M"
else
  echo "::notice title=Monkey::1500 случайных действий — без падений"
fi

# Английский интерфейс: переключаем систему на en-US и снимаем главный экран и настройки
adb shell setprop persist.sys.locale en-US
adb shell setprop ctl.restart zygote
sleep 5
for i in $(seq 1 90); do adb shell pm path android >/dev/null 2>&1 && break; sleep 2; done
sleep 10
mkdir -p screens
adb shell am start -W -n dev.rackly/.MainActivity >/dev/null 2>&1
sleep 6
adb exec-out screencap -p > screens/40-english-home.png
adb shell input swipe 540 1400 540 400 300 >/dev/null 2>&1
sleep 2
adb exec-out screencap -p > screens/41-english-scrolled.png
echo "::notice title=English::снимки 40-41"
