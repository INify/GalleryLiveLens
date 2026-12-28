#!/system/bin/sh
# Kernel inotifyd event handler for Gallery Live Lens auto-wake.
# Triggered only when com.miui.gallery writes to files/debug_log/ (0% CPU when idle).

STAMP=/dev/gallery_livelens_last_wake
NOW=$(date +%s)
LAST=0
[ -f "$STAMP" ] && LAST=$(cat "$STAMP" 2>/dev/null)
case "$LAST" in ''|*[!0-9]*) LAST=0 ;; esac
[ $((NOW - LAST)) -lt 4 ] && exit 0

# Ignore background Gallery writes; only wake when Gallery is foreground on Display 0
# and NOT in share or edit screens (e.g. PhotoEditor whose class name contains com.miui.gallery).
INFO=$(dumpsys window displays 2>/dev/null | awk '/Display: mDisplayId=0/{in0=1;next} /Display: mDisplayId=/{in0=0} in0 && /mCurrentFocus=|mFocusedApp=/{print}')
CUR=$(printf '%s\n' "$INFO" | grep 'mCurrentFocus=' | head -n 1)
APP=$(printf '%s\n' "$INFO" | grep 'mFocusedApp=' | head -n 1)

case "$CUR|$APP" in
    *com.miui.mediaeditor/*|*com.miuix.editor/*|*com.android.intentresolver/*|*com.miui.mishare*|*GallerySystemShareDialogActivity*|*ChooserActivity*|*ResolverActivity*|*ShareDialog*|*ShareActivity*|*ShareSheet*|*PhotoEditor*|*VideoEditor*|*CropperActivity*|*PickGalleryActivity*)
        exit 0
        ;;
esac

case "$CUR" in
    *com.miui.gallery/*) ;;
    ""|*mCurrentFocus=null*)
        case "$APP" in
            *com.miui.gallery/*) ;;
            *) exit 0 ;;
        esac
        ;;
    *) exit 0 ;;
esac

echo "$NOW" > "$STAMP"

am start-foreground-service \
    -a io.github.inify.gallerylivelens.ACTION_GALLERY_ENTER \
    --ez extra_auto_triggered true \
    -n io.github.inify.gallerylivelens/.service.LiveLensOverlayService >/dev/null 2>&1 &
