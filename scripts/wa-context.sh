#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_ROOT="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS_DIR=""

if [ -d "$SDK_ROOT/build-tools" ]; then
  BUILD_TOOLS_DIR="$(find "$SDK_ROOT/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
fi

AAPT2="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/aapt2}"
DEXDUMP="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/dexdump}"
APKSIGNER="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/apksigner}"
APKANALYZER="$SDK_ROOT/cmdline-tools/latest/bin/apkanalyzer"

usage() {
  cat <<'EOF'
Usage: ./scripts/wa-context.sh <command> [args]

Commands:
  hooks [query]               Search WaEnhancer Unobfuscator, listeners, MenuHome, ViewHookDispatcher
  features                    List registered Feature classes and preference keys
  versions                    Show supported WhatsApp versions and trusted APK download sources
  verify-apk <whatsapp.apk>   Verify APK package, version, and signing certificate via apksigner
  apk <whatsapp.apk> [query]  Inspect a WhatsApp APK for real resource IDs, strings, and activities
  verify                      Validate XML files and verify all custom fork features & updater hooks
EOF
}

cmd="${1:-}"
shift || true

case "$cmd" in
  hooks)
    query="${1:-}"
    echo "=== WaEnhancer Hook Loaders (Unobfuscator.kt) ==="
    if [ -n "$query" ]; then
      rg -n -i "$query" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/Unobfuscator.kt" || true
      echo ""
      echo "=== Feature Listeners & Dispatchers ==="
      rg -n -i "$query" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/listeners/" \
        "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/ViewHookDispatcher.kt" \
        "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/others/MenuHome.kt" || true
    else
      rg -n "^\s*fun load" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/Unobfuscator.kt" | head -n 120
      echo ""
      echo "=== Listeners ==="
      ls -1 "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/listeners/"
    fi
    ;;

  features)
    echo "=== FeatureRegistry.kt ==="
    rg -n "::class\.java" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/FeatureRegistry.kt"
    echo ""
    echo "=== Custom Preference Keys (fragment_privacy.xml) ==="
    rg -n 'app:key=' "$REPO_ROOT/app/src/main/res/xml/fragment_privacy.xml"
    ;;

  versions)
    echo "=== Supported WhatsApp Versions (arrays.xml) ==="
    rg -n -A 8 "supported_versions_wpp|supported_versions_business" "$REPO_ROOT/app/src/main/res/values/arrays.xml" || true
    echo ""
    echo "=== Trusted WhatsApp APK Sources ==="
    cat <<'EOF'
1. Official WhatsApp: https://www.whatsapp.com/android
2. APKMirror (WhatsApp): https://www.apkmirror.com/apk/whatsapp-inc/whatsapp/
3. APKMirror (Business): https://www.apkmirror.com/apk/whatsapp-inc/whatsapp-business/
4. Uptodown (archived): https://whatsapp-messenger.en.uptodown.com/android/versions
5. APKPure (fallback): https://apkpure.com/whatsapp-android/com.whatsapp/versions

Note: Do not bypass CAPTCHAs or anti-bot checks. Always run verify-apk after downloading.
EOF
    ;;

  verify-apk)
    apk_path="${1:-}"
    if [ -z "$apk_path" ] || [ ! -f "$apk_path" ]; then
      echo "Error: provide a valid path to a WhatsApp APK." >&2
      usage
      exit 1
    fi
    echo "=== Package & Version ==="
    if [ -x "${AAPT2:-}" ]; then
      "$AAPT2" dump badging "$apk_path" | grep -E "package:|sdkVersion:|targetSdkVersion:" | head -n 5 || true
    fi
    echo ""
    echo "=== Signature Verification (apksigner) ==="
    if [ -x "${APKSIGNER:-}" ]; then
      "$APKSIGNER" verify --print-certs "$apk_path" | head -n 20
    else
      echo "apksigner not found under $SDK_ROOT/build-tools" >&2
      exit 1
    fi
    ;;

  apk)
    apk_path="${1:-}"
    query="${2:-locked|chat_lock|contact_photo|security_card}"
    if [ -z "$apk_path" ] || [ ! -f "$apk_path" ]; then
      echo "Error: provide a valid path to a WhatsApp APK." >&2
      usage
      exit 1
    fi

    echo "=== APK Summary ==="
    if [ -x "${AAPT2:-}" ]; then
      "$AAPT2" dump badging "$apk_path" | grep -E "package:|sdkVersion:|targetSdkVersion:|application-label:" | head -n 10 || true
      echo ""
      echo "=== Matching Resource IDs & Strings ($query) ==="
      "$AAPT2" dump resources "$apk_path" 2>/dev/null | grep -i -E "resource 0x.*($query)" | head -n 80 || true
    else
      echo "aapt2 not found under $SDK_ROOT/build-tools" >&2
    fi

    echo ""
    echo "=== Matching Manifest Activities ($query) ==="
    if [ -x "$APKANALYZER" ]; then
      "$APKANALYZER" manifest print "$apk_path" 2>/dev/null | grep -i -E "android:name=.*($query|Locked|ContactInfo|GroupChatInfo)" | head -n 50 || true
    elif [ -x "${AAPT2:-}" ]; then
      "$AAPT2" dump xmltree "$apk_path" --file AndroidManifest.xml 2>/dev/null | grep -i -E "($query|Locked|ContactInfo|GroupChatInfo)" | head -n 50 || true
    fi
    ;;

  verify)
    echo "=== Validating XML files ==="
    python3 -c "
import glob, xml.etree.ElementTree as ET
files = glob.glob('$REPO_ROOT/app/src/main/res/xml/*.xml') + ['$REPO_ROOT/app/src/main/res/values/strings.xml', '$REPO_ROOT/app/src/main/res/values/arrays.xml']
for f in files:
    ET.parse(f)
print(f'Validated {len(files)} XML files cleanly.')
"
    echo "=== Verifying Custom Features & Fork Updater ==="
    test -f "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/privacy/HideLockedChats.kt"
    grep -q "conversations_swipe_to_reveal_locked_chats_stub" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/privacy/HideLockedChats.kt"
    grep -q "loadLockedChatsContainerClass" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/Unobfuscator.kt"
    grep -q "Activity::class.java" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/privacy/HideLockedChats.kt"
    grep -q "HideLockedChats::class.java" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/FeatureRegistry.kt"
    grep -q "LOCKED_CHATS(" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/utils/HomeButton.kt"
    grep -q 'app:key="hide_locked_chats"' "$REPO_ROOT/app/src/main/res/xml/fragment_privacy.xml"
    grep -q 'name="locked_chats_menu_title"' "$REPO_ROOT/app/src/main/res/values/strings.xml"

    test -f "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/media/CustomProfilePhoto.kt"
    grep -q "ContactItemListener" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/media/CustomProfilePhoto.kt"
    grep -q "CustomProfilePhoto::class.java" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/FeatureRegistry.kt"
    grep -q 'app:key="custom_profile_photo"' "$REPO_ROOT/app/src/main/res/xml/fragment_privacy.xml"
    grep -q 'name="custom_profile_photo"' "$REPO_ROOT/app/src/main/res/values/strings.xml"

    grep -q "Itzmepromgitman/WaEnhancer" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/UpdateChecker.kt"
    grep -q "Itzmepromgitman/WaEnhancer" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/ui/fragments/HomeFragment.kt"

    echo "=== Verifying Startup & Hot-Path Optimizations ==="
    grep -q 'COMPACT_PREFIX = "v4|"' "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/UnobfuscatorCache.kt"
    grep -q "fun warmUpStrings()" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/UnobfuscatorCache.kt"
    grep -q '"loadFreezeSeenMethod"' "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/Unobfuscator.kt"
    grep -q "injectedAssets" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/patch/GlobalResourceHooker.kt"
    grep -q "installHooksLocked" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/components/SharedPreferencesWrapper.kt"
    grep -q "JOB_ANOMALY_DETECTORS_PROP = 1442" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/general/PropsHook.kt"
    grep -q "deferSetFlags" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/privacy/HideLockedChats.kt"
    grep -q "binarySearch(idsFilter" "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/features/general/Others.kt"
    grep -q 'getBoolean("update_check", false)' "$REPO_ROOT/app/src/main/java/com/wmods/wppenhacer/xposed/core/FeatureLoader.kt"
    echo "All custom feature, updater & optimization checks PASSED!"
    ;;

  *)
    usage
    exit 1
    ;;
esac
