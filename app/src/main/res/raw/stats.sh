export LC_ALL=C
echo @@time; date +%s
echo @@load; cat /proc/loadavg
echo @@cpu1; head -n1 /proc/stat
echo @@net1; cat /proc/net/dev
sleep 1
echo @@cpu2; head -n1 /proc/stat
echo @@net2; cat /proc/net/dev
echo @@mem; grep -E '^(MemTotal|MemAvailable|SwapTotal|SwapFree):' /proc/meminfo
echo @@disk; df -PB1 -x tmpfs -x devtmpfs -x squashfs -x overlay -x efivarfs 2>/dev/null | tail -n +2
echo @@uptime; cat /proc/uptime
echo @@os; cat /proc/sys/kernel/hostname; ( . /etc/os-release 2>/dev/null; echo "${PRETTY_NAME:-Linux}" ); uname -r; nproc
echo @@ps; ps -eo pid=,pcpu=,pmem=,comm= --sort=-pcpu | head -n 6
echo @@failed; systemctl --failed --no-legend --plain --no-pager 2>/dev/null | awk '{print $1}'
echo @@wg
if ! command -v wg >/dev/null 2>&1; then
  echo NOWG
else
  if [ "$(id -u)" = 0 ]; then out=$(wg show all dump 2>/dev/null); rc=$?
  else out=$(sudo -n wg show all dump 2>/dev/null); rc=$?; fi
  if [ $rc -ne 0 ]; then echo NOACCESS
  else printf '%s\n' "$out" | awk -F'\t' 'BEGIN{OFS="\t"} NF==5{$2="-"} NF>0{print}'; fi
fi
echo @@end
