# SPDX-License-Identifier: Apache-2.0
#
# iDroid's additions to the Andarium product. The product makefile inherits
# this file when the overlay is present at vendor/idroid.

PRODUCT_PACKAGES += \
    IDroidLauncher \
    IDroidFrameworkOverlay \
    IDroidMediaProviderOverlay \
    IDroidHost \
    IDroidBrowser \
    IDroidWebView \
    privapp_allowlist_app.iemu.idroid.host.xml

# Every WebView is the device's web view (IDroidWebView), so LineageOS's
# Chromium WebView does not ship.
PRODUCT_PACKAGES_EXCLUDE += webview

# The home screen is IDroidLauncher, with the navigation bar SystemUI draws
# (release/aconfig: no taskbar on phones). Both navigation modes stay: the
# host recognises the gestures over the native launcher.
PRODUCT_PACKAGES_EXCLUDE += \
    Launcher3QuickStep \
    Launcher3Overlay

# What config/idroid.config chooses: Play services, root's manager and the
# preloaded applications, which are compiled ahead of time in full
# (tools/idroid-config.py writes this file; docs/build-config.md).
include vendor/idroid/config/options.mk
# The libraries tools/apply.sh takes out of prebuilt APKs that must stay
# unchanged (prebuilts.lock, libs=), beside their applications.
-include $(wildcard vendor/idroid/packages/*/libraries.mk)
# Their file modes (config.fs beside libraries.mk).
TARGET_FS_CONFIG_GEN += $(wildcard vendor/idroid/packages/*/config.fs)

# The revision of the iDroid repository the image was built from
# (tools/apply.sh writes it).
ifneq ($(wildcard vendor/idroid/config/revision.txt),)
PRODUCT_COPY_FILES += \
    vendor/idroid/config/revision.txt:$(TARGET_COPY_OUT_PRODUCT)/etc/idroid/revision.txt
endif

# The device's location serves the "gps" and "network" providers.
PRODUCT_COPY_FILES += \
    vendor/idroid/config/idroid_location.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/permissions/idroid_location.xml
