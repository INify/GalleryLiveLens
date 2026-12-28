#!/system/bin/sh
# KernelSU Manager "Action" button: opens Gallery Live Lens settings UI.

am start -n io.github.inify.gallerylivelens/.ui.MainActivity >/dev/null 2>&1
echo "Opened Gallery Live Lens settings."
