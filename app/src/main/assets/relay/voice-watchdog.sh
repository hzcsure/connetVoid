#!/system/bin/sh
# 看门狗：只要 /sdcard/voice/stop 不存在，就保证 voice-daemon2.sh 一直在跑。
# 由 voice_start2.sh 通过 TvService（root）用 setsid 拉起，独立会话，不受 ssh 断连影响。
export PATH=/system/bin:/system/xbin:/vendor/bin

D=/sdcard/voice
LOG_MAX=524288          # 与 voice-daemon2.sh 共用 daemon.log，同样的轮转阈值
LOG_KEEP=200
mkdir -p $D
chmod 755 $D

# 本脚本只在启停/拉起时写日志，频率极低，每写一行检查一次即可
trim_log() {
  sz=$(/system/bin/ls -l $D/daemon.log 2>/dev/null | /system/bin/awk '{print $5}')
  [ -z "$sz" ] && return
  [ "$sz" -le $LOG_MAX ] && return
  /system/bin/tail -n $LOG_KEEP $D/daemon.log > $D/daemon.log.tmp \
    && /system/bin/mv -f $D/daemon.log.tmp $D/daemon.log
}

log() {
  echo "$(date +%H:%M:%S) $*" >> $D/daemon.log
  trim_log
}

# 单实例：已有活着的看门狗就退出
if [ -f $D/watchdog.pid ]; then
  old=$(cat $D/watchdog.pid)
  if [ -n "$old" ] && kill -0 "$old" 2>/dev/null; then
    echo "watchdog already running pid=$old"
    exit 0
  fi
fi
echo $$ > $D/watchdog.pid
log "watchdog start pid=$$"

alive() {
  [ -f $D/daemon.pid ] || return 1
  p=$(cat $D/daemon.pid)
  [ -n "$p" ] || return 1
  kill -0 "$p" 2>/dev/null
}

while [ ! -f $D/stop ]; do
  if ! alive; then
    log "watchdog: daemon not alive, starting"
    setsid /system/bin/sh $D/voice-daemon2.sh >/dev/null 2>&1 &
    sleep 2
  fi
  sleep 5
done

rm -f $D/watchdog.pid
log "watchdog exit"
