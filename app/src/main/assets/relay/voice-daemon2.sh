#!/system/bin/sh
# root 中继：持续采集 PDM 麦克风（pcm3c），切成 20 秒一段供 app 读取。
# 采样率必须 48k：tinycap 在 16k 上是劣质降采样，1kHz 以上几乎全被削掉。
export PATH=/system/bin:/system/xbin:/vendor/bin

D=/sdcard/voice
KEEP_SEGS=5             # 滑动窗口：只留最近 5 段
LOG_MAX=524288          # daemon.log 超过 512KB 就轮转
LOG_KEEP=200            # 轮转后只留最后 200 行
mkdir -p $D
chmod 755 $D

# 日志轮转：超限时截断到尾部 LOG_KEEP 行（mv 原子，并发追加最坏丢几行日志）
trim_log() {
  sz=$(/system/bin/ls -l $D/daemon.log 2>/dev/null | /system/bin/awk '{print $5}')
  [ -z "$sz" ] && return
  [ "$sz" -le $LOG_MAX ] && return
  /system/bin/tail -n $LOG_KEEP $D/daemon.log > $D/daemon.log.tmp \
    && /system/bin/mv -f $D/daemon.log.tmp $D/daemon.log
}

n=0
log() {
  echo "$(date +%H:%M:%S) $*" >> $D/daemon.log
  n=$((n + 1))
  # 每 50 行才检查一次，避免每行都 fork 两个进程
  if [ $((n % 50)) -eq 0 ]; then trim_log; fi
}

# 启动清理：目录里的 seg 索引可能是断裂的（旧脚本 / 索引重置留下的孤立段），
# 循环里按 i-KEEP_SEGS 删窗口永远碰不到它们，所以启动时按索引倒序只留最近 KEEP_SEGS 段
prune_old_segs() {
  kept=0
  for f in $(/system/bin/ls $D 2>/dev/null \
      | /system/bin/sed -n 's/^seg_\([0-9]*\)\.wav$/\1/p' \
      | /system/bin/sort -rn); do
    kept=$((kept + 1))
    if [ $kept -gt $KEEP_SEGS ]; then
      /system/bin/rm -f $D/seg_$f.wav $D/seg_$f.err
    fi
  done
}

echo $$ > $D/daemon.pid
log "daemon start pid=$$"
trim_log
prune_old_segs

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
  j=$((i - KEEP_SEGS))
  if [ $j -gt 0 ]; then rm -f $D/seg_$j.wav $D/seg_$j.err; fi
done

rm -f $D/daemon.pid
log "daemon exit"
