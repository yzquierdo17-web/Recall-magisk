#!/system/bin/sh
# Magisk runs this during install. The APK and permission XML are mounted
# from $MODPATH/system automatically; we just print status and fix perms.
ui_print "- Installing Recall as a privileged system app"
set_perm_recursive "$MODPATH/system" 0 0 0755 0644
ui_print "- Reboot, then open Recall and grant permissions"
