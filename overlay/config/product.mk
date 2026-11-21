# SPDX-License-Identifier: Apache-2.0
#
# iDroid's additions to the Andarium product. The product makefile inherits
# this file when the overlay is present at vendor/idroid.

PRODUCT_PACKAGES += \
    IDroidFrameworkOverlay \
    IDroidMediaProviderOverlay \
    IDroidHost \
    IDroidWebView \
    privapp_allowlist_org.idroid.host.xml

# The revision of the iDroid repository the image was built from
# (tools/apply.sh writes it).
ifneq ($(wildcard vendor/idroid/config/revision.txt),)
PRODUCT_COPY_FILES += \
    vendor/idroid/config/revision.txt:$(TARGET_COPY_OUT_PRODUCT)/etc/idroid/revision.txt
endif

# The device's location serves the "gps" and "network" providers.
PRODUCT_COPY_FILES += \
    vendor/idroid/config/idroid_location.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/permissions/idroid_location.xml

# Resources system_server reads before runtime overlays apply, compiled into
# framework-res: the WebView provider list, which WebViewUpdateService reads
# once as it starts.
PRODUCT_ENFORCE_RRO_EXCLUDED_OVERLAYS += vendor/idroid/no-rro
PRODUCT_PACKAGE_OVERLAYS += vendor/idroid/no-rro
