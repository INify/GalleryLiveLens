#!/system/bin/sh
# KernelSU / Magisk / APatch late_start service script.
# Watches Xiaomi Gallery debug_log via kernel inotify (0% CPU / 0 wakeups when Gallery is closed)
# and wakes LiveLensOverlayService automatically on entry.

MODDIR=${0%/*}
WATCH_DIR="/data/user/0/com.miui.gallery/files/debug_log"
HANDLER="$MODDIR/gallery_livelens_on_event.sh"

# Locate busybox / toybox with inotifyd support
BUSYBOX=""
for bin in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox /system/bin/toybox; do
    if [ -x "$bin" ]; then
        BUSYBOX="$bin"
        break
    fi
done
[ -n "$BUSYBOX" ] || exit 0

# Wait for boot completion and user 0 storage decryption
tries=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$tries" -lt 60 ]; do
    sleep 2
    tries=$((tries + 1))
done

tries=0
while [ ! -d "$WATCH_DIR" ] && [ "$tries" -lt 30 ]; do
    sleep 2
    tries=$((tries + 1))
done

[ -d "$WATCH_DIR" ] || exit 0
[ -x "$HANDLER" ] || chmod 755 "$HANDLER"

# Kill any existing watcher for this handler
pkill -f "inotifyd $HANDLER" 2>/dev/null

exec "$BUSYBOX" inotifyd "$HANDLER" "$WATCH_DIR:cw" </dev/null >/dev/null 2>&1 &
