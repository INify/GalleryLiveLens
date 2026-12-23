#!/system/bin/sh
# Clean up background watcher, temporary state, and bundled companion APK on module removal.

MODDIR=${0%/*}
PKG="io.github.inify.gallerylivelens"

pkill -f "inotifyd $MODDIR/gallery_livelens_on_event.sh" 2>/dev/null
rm -f /dev/gallery_livelens_last_wake

# Wait for PackageManager to come online after boot (non-blocking) before uninstalling the APK
(
    tries=0
    while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$tries" -lt 60 ]; do
        sleep 2
        tries=$((tries + 1))
    done

    tries=0
    while ! pm path android >/dev/null 2>&1 && [ "$tries" -lt 30 ]; do
        sleep 2
        tries=$((tries + 1))
    done

    am force-stop "$PKG" 2>/dev/null
    pm uninstall "$PKG" >/dev/null 2>&1 || pm uninstall --user 0 "$PKG" >/dev/null 2>&1
) </dev/null >/dev/null 2>&1 &
