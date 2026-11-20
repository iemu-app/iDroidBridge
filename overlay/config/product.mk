# SPDX-License-Identifier: Apache-2.0
#
# iDroid's additions to the Andarium product. The product makefile inherits
# this file when the overlay is present at vendor/idroid.

PRODUCT_PACKAGES += \
    IDroidFrameworkOverlay \
    IDroidMediaProviderOverlay \
    IDroidHost \
    privapp_allowlist_org.idroid.host.xml

# The device's location serves the "gps" and "network" providers.
PRODUCT_COPY_FILES += \
    vendor/idroid/config/idroid_location.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/permissions/idroid_location.xml
