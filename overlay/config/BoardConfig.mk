# SPDX-License-Identifier: Apache-2.0
#
# iDroid's board additions. The board configuration includes this file when
# the overlay is present at vendor/idroid.

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += vendor/idroid/sepolicy/system_ext/private

# Prebuilt applications that must stay byte for byte as their publishers
# signed them keep their libraries compressed, which the device never
# extracts for a bundled application; the build installs them beside the
# application with PRODUCT_COPY_FILES (product.mk, libraries.mk), which
# otherwise refuses ELF files.
BUILD_BROKEN_ELF_PREBUILT_PRODUCT_COPY_FILES := true
