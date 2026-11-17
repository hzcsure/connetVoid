#!/system/bin/sh
# root 中继：持续采集 PDM 麦克风（pcm3c），切成 20 秒一段供 app 读取。
# 采样率必须 48k：tinycap 在 16k 上是劣质降采样，1kHz 以上几乎全被削掉。
export PATH=/system/bin:/system/xbin:/vendor/bin

D=/sdcard/voice
mkdir -p $D
chmod 755 $D
log() { echo "$(date +%H:%M:%S) $*" >> $D/daemon.log; }

echo $$ > $D/daemon.pid
log "daemon start pid=$$"

i=$(/system/bin/ls $D 2>/dev/null | /system/bin/sed -n 's/^seg_\([0-9]*\)\.wav$/\1/p' | /system/bin/sort -n | /system/bin/tail -1)
[ -z "$i" ] && i=0
fails=0

while [ ! -f $D/stop ]; do
  i=$((i + 1))
  /system/bin/tinycap $D/seg_$i.wav -D 0 -d 3 -c 2 -r 48000 -b 16 -T 20 > $D/seg_$i.err 2>&1
  sz=$(/system/bin/ls -l $D/seg_$i.wav 2>/dev/null | /system/bin/awk '{print $5}')
  log "seg_$i size=${sz:-0}"
  if [ -z "$sz" ] || [ "$sz" -le 44 ]; then
    fails=$((fails + 1))
    log "capture failed($fails): $(/system/bin/head -2 $D/seg_$i.err | /system/bin/tr '\n' ' ')"
    rm -f $D/seg_$i.wav
    i=$((i - 1))
    # 连续失败时逐步退避，避免刷屏和空转
    if [ $fails -gt 5 ]; then sleep 10; else sleep 3; fi
  else
    fails=0
  fi
  j=$((i - 5))
  if [ $j -gt 0 ]; then rm -f $D/seg_$j.wav $D/seg_$j.err; fi
done

rm -f $D/daemon.pid
log "daemon exit"
