# SPDX-License-Identifier: Apache-2.0
#
# iDroid's additions to the Andarium product. The product makefile inherits
# this file when the overlay is present at vendor/idroid.

PRODUCT_PACKAGES += \
    IDroidFrameworkOverlay \
    IDroidMediaProviderOverlay \
    IDroidHost \
    privapp_allowlist_org.idroid.host.xml
