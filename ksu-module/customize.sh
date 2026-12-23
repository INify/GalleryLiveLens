#!/system/bin/sh
# KernelSU / Magisk / APatch all-in-one installer for Gallery Live Lens.

PKG="io.github.inify.gallerylivelens"
TMP_APK="/data/local/tmp/GalleryLiveLens.apk"

ui_print "*********************************************"
ui_print "  Gallery Live Lens (All-in-One Root Module)"
ui_print "  Offline PP-OCRv6 Live Text & QR Peek/Pop"
ui_print "*********************************************"

# 1. Install bundled APK (non-incremental so f2fs/SELinux stays clean)
if [ -f "$MODPATH/GalleryLiveLens.apk" ]; then
    ui_print "- Installing Gallery Live Lens APK..."
    cp -f "$MODPATH/GalleryLiveLens.apk" "$TMP_APK"
    chmod 644 "$TMP_APK"
    if pm install -r --no-incremental "$TMP_APK" >/dev/null 2>&1; then
        ui_print "  APK installed (--no-incremental)."
    elif pm install -r "$TMP_APK" >/dev/null 2>&1; then
        ui_print "  APK installed."
    else
        ui_print "! Warning: pm install failed; install GalleryLiveLens.apk manually after reboot."
    fi
    rm -f "$TMP_APK"
    # Remove duplicate APK from module directory to save ~45MB storage
    rm -f "$MODPATH/GalleryLiveLens.apk"
fi

# 2. Grant overlay, storage, notification, and background keep-alive permissions
ui_print "- Configuring permissions & power whitelist..."
appops set "$PKG" SYSTEM_ALERT_WINDOW allow 2>/dev/null
appops set "$PKG" MANAGE_EXTERNAL_STORAGE allow 2>/dev/null
appops set "$PKG" RUN_IN_BACKGROUND allow 2>/dev/null
appops set "$PKG" RUN_ANY_IN_BACKGROUND allow 2>/dev/null
pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null
pm grant "$PKG" android.permission.READ_MEDIA_IMAGES 2>/dev/null
dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1

# 3. Clean up any legacy standalone service.d scripts to avoid duplicate watchers
if [ -f /data/adb/service.d/gallery_livelens_trigger.sh ] || [ -f /data/adb/gallery_livelens_on_event.sh ]; then
    ui_print "- Removing legacy standalone trigger scripts..."
    pkill -f "inotifyd /data/adb/gallery_livelens_on_event.sh" 2>/dev/null
    rm -f /data/adb/service.d/gallery_livelens_trigger.sh /data/adb/gallery_livelens_on_event.sh
fi

# 4. Set executable permissions on module scripts
chmod 755 "$MODPATH/service.sh" \
          "$MODPATH/gallery_livelens_on_event.sh" \
          "$MODPATH/action.sh" \
          "$MODPATH/uninstall.sh" 2>/dev/null

ui_print "- Done! Reboot to activate zero-touch Gallery auto-wake."
ui_print "! IMPORTANT: After reboot, open KernelSU / Magisk / APatch Manager"
ui_print "  and grant Superuser (Root) permission to Gallery Live Lens."
ui_print "  (You can also tap Action in KernelSU Manager to open settings.)"
