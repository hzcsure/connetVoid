#!/system/bin/sh
# 启动器：由 TvService 以 root 执行，负责把看门狗放进独立会话。
export PATH=/system/bin:/system/xbin:/vendor/bin
D=/sdcard/voice
mkdir -p $D
chmod 755 $D
rm -f $D/stop

# PDM 麦增益。出厂默认 1 时 ch1 仅 -61 dBFS（Vosk 基本解不出字）；
# 实测 32 ≈ -41 dBFS 且人声不削顶（peak≈24k/32768），64 会削顶反而更差。
# mixer 控件重启即复位，所以固化在启动器里；可用 TVPDM_GAIN 覆盖。
G=${TVPDM_GAIN:-32}
if [ -x /system/bin/tinymix ]; then
  tinymix -D 0 "pdm gain" $G >/dev/null 2>&1
  echo "pdm gain -> $(tinymix -D 0 "pdm gain")"
fi

setsid /system/bin/sh $D/voice-watchdog.sh >/dev/null 2>&1 &
sleep 2
echo "watchdog started"
