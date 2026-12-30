---
name: waenhancer-dev
description: Living development guide for building, optimizing, verifying, and maintaining custom Xposed/LSPosed features in the Itzmepromgitman/WaEnhancer fork. Always consult and update this skill before adding or modifying WhatsApp hooks.
---

# WaEnhancer Fork Development Skill

This skill is the **living source of truth** for developing features in `Itzmepromgitman/WaEnhancer` (fork of `Waenhancer-Dev/WaEnhancer`). Update the **Lessons Learned** and **Custom Features** sections whenever a new feature, hook, or fix is verified.

## 1. Before Writing Any Hook (Mandatory Context Gathering)

**Never guess WhatsApp resource IDs, class names, or obfuscated method names.** Run:

```bash
./scripts/wa-context.sh hooks <keyword>
./scripts/wa-context.sh features
```

If a WhatsApp APK is available locally, always inspect it first using the preinstalled SDK tools (`aapt2`, `apksigner`, `apkanalyzer`, `dexdump`):

```bash
./scripts/wa-context.sh versions
./scripts/wa-context.sh verify-apk /path/to/whatsapp.apk
./scripts/wa-context.sh apk /path/to/whatsapp.apk "locked|chat_lock|contact_photo"
```

### Trusted WhatsApp APK Sources (For Context Inspection)

Never commit downloaded `.apk` files into the repository (keep them in scratch or `/tmp`). Always match the version range from `app/src/main/res/values/arrays.xml` (`supported_versions_wpp` / `supported_versions_business`) and prefer official/verified sources:

1. **Official WhatsApp website (primary):** `https://www.whatsapp.com/android` — direct official signed APK (`com.whatsapp`).
2. **APKMirror (archived & specific versions):** `https://www.apkmirror.com/apk/whatsapp-inc/whatsapp/` and `https://www.apkmirror.com/apk/whatsapp-inc/whatsapp-business/` — verifies Meta/WhatsApp LLC signatures before publishing.
3. **Uptodown (fallback for archived builds):** `https://whatsapp-messenger.en.uptodown.com/android/versions`
4. **APKPure (fallback only):** `https://apkpure.com/whatsapp-android/com.whatsapp/versions` — always double-check signature with `verify-apk`.

> **Important:** Automated downloads from sites protected by CAPTCHAs or anti-bot checks must **not** be bypassed. If a direct download is gated in a remote environment, download from the official source or ask the user to upload the APK into the workspace. Always run `./scripts/wa-context.sh verify-apk <file>` to confirm `com.whatsapp` / `com.whatsapp.w4b` and inspect the signer SHA-256 fingerprint before trusting an APK.

## 2. WaEnhancer Architecture Map

| Component | File | Purpose |
| --- | --- | --- |
| Xposed Entry | `app/src/main/java/com/wmods/wppenhacer/WppXposed.kt` | Hooks `Instrumentation.callApplicationOnCreate` inside `com.whatsapp` / `com.whatsapp.w4b` |
| Feature Loader | `app/src/main/java/com/wmods/wppenhacer/xposed/core/FeatureLoader.kt` | Initializes `RemotePrefs`, `WaContactWpp`, `WppCore`, and runs every feature in `FeatureRegistry` |
| Remote Preferences | `app/src/main/java/com/wmods/wppenhacer/xposed/core/RemotePrefs.kt` | Reads synced module prefs via libxposed store or `PrefsProvider` |
| Feature Registry | `app/src/main/java/com/wmods/wppenhacer/xposed/core/FeatureRegistry.kt` | All `Feature` classes instantiated reflectively with `(ClassLoader, SharedPreferences)` |
| Feature Search | `app/src/main/java/com/wmods/wppenhacer/utils/FeatureCatalog.kt` | Registers settings entries in WaEnhancer's search bar |
| DexKit Loaders | `app/src/main/java/com/wmods/wppenhacer/xposed/core/devkit/Unobfuscator.kt` | All obfuscation-safe WhatsApp class/method/field loaders |
| Home Row Listener | `app/src/main/java/com/wmods/wppenhacer/xposed/features/listeners/ContactItemListener.kt` | Fires `onBind(waContact, view)` on **every** chat list row bind (`contact_photo` `ImageView`) |
| Message Row Listener | `app/src/main/java/com/wmods/wppenhacer/xposed/features/listeners/ConversationItemListener.kt` | Fires on message bubble bind |
| Home 3-Dot Menu | `app/src/main/java/com/wmods/wppenhacer/xposed/features/others/MenuHome.kt` | Hosts `HomeButton` items in WhatsApp's Home overflow menu / toolbar |
| Home Button Enum | `app/src/main/java/com/wmods/wppenhacer/utils/HomeButton.kt` | Defines toolbar/3-dot menu button IDs, icons, and defaults |
| View Hook Dispatcher | `app/src/main/java/com/wmods/wppenhacer/xposed/core/ViewHookDispatcher.kt` | Shared `onAttachedToWindow`, `onSetFlags`, and `onFrameLayoutMeasured` hooks (avoid duplicate global `View` hooks) |
| AB Props Override | `app/src/main/java/com/wmods/wppenhacer/xposed/features/general/PropsHook.kt` | Overrides WhatsApp AB prop booleans/ints/strings |
| Contact Helper | `app/src/main/java/com/wmods/wppenhacer/xposed/core/components/WaContactWpp.kt` | Wraps `WaContact`, `getWaContactFromJid()`, and `getProfilePhoto(fullImage)` |
| Updater (in-WA) | `app/src/main/java/com/wmods/wppenhacer/UpdateChecker.kt` | Checks `Itzmepromgitman/WaEnhancer/releases/latest` |
| Updater (Dashboard) | `app/src/main/java/com/wmods/wppenhacer/ui/fragments/HomeFragment.kt` | Dashboard update card checking `Itzmepromgitman/WaEnhancer/releases/latest` |
| CI Sync & Build | `.github/workflows/sync-and-build.yml` | Daily upstream merge (`-X ours`), feature verification, persistent signing, release publish |

## 3. Custom Features Registry (This Fork)

| Feature | Key | Main File | Key Hooks Used |
| --- | --- | --- | --- |
| Hide Locked Chats | `hide_locked_chats` | `xposed/features/privacy/HideLockedChats.kt` | `ViewStub.inflate()` on `conversations_swipe_to_reveal_locked_chats_stub` (`0x7f0b1206`), `Unobfuscator.loadLockedChatsContainerClass` (`setOnLockedChatsInflateListener`), `MenuHome` (`HomeButton.LOCKED_CHATS`), `Activity::class.java.dispatchTouchEvent` (double right swipe with `rawX`/`rawY` + `ACTION_MOVE` + `ACTION_CANCEL`), `BiometricPrompt` / `KeyguardManager` auth gate, `ListView.addHeaderView`, BFS + `OnGlobalLayoutListener` safety net |
| Custom Profile Photo | `custom_profile_photo` | `xposed/features/media/CustomProfilePhoto.kt` | `ContactItemListener.contactListeners` + circular `LruCache`, `Unobfuscator.loadGetProfilePhotoMethod` (`ConcurrentHashMap` index + bypass flag for real photo), `ContactInfoActivity` / `GroupChatInfoActivity` card + 3-dot menu fallback |
| Fork Auto-Updater | — | `UpdateChecker.kt`, `HomeFragment.kt`, `AboutActivity.kt` | Points to `Itzmepromgitman/WaEnhancer/releases/latest`, parses hash via `substringAfterLast("-")`, opens direct `.apk` download URL |

## 3.1 Verified Official WhatsApp APK Findings (`2.27.1.71`, `versionCode=270107149`)

Direct official download URL (verified HTTP 200, `CN=WhatsApp LLC`, SHA-256 `fb920d381bee1b2093f27dc8f13d994da629dc91887d0529b35c9a2dc4f4a6c2`):
```bash
curl -fSL -o /tmp/WhatsApp.apk "https://www.whatsapp.com/android/current/WhatsApp.apk"
```

Verified IDs & classes inside WhatsApp `2.27.1.71`:
- **`0x7f0b1206` → `id/conversations_swipe_to_reveal_locked_chats_stub`** (`ViewStub` inflated by `X.1mU`, which extends `FrameLayout` and exposes public final `setOnLockedChatsInflateListener(Runnable)`). **Do NOT hide `X.1mU` itself** because it holds other header views too — hide only the inflated stub view!
- **Row controller `X.2EA`** (constructed inside `X.1mU` right after `stub.inflate()`): holds `View` (`A02`), `LottieAnimationView` (`A03`, animated lock-bubble icon), and `WDSTextView` (`A04`, `"Locked chats"`).
- **Manifest activities:**
  - `com.whatsapp.conversation.conversationslist.LockedConversationsActivity`
  - `com.whatsapp.conversation.conversationslist.ArchivedConversationsActivity`
  - `com.whatsapp.chatlock.ui.HideLockedChatsActivity`
  - `com.whatsapp.chatlock.ui.ChatLockSettingsActivity`
  - `com.whatsapp.chatlock.ui.ChatLockRequestAuthInterstitialActivity`
- **Profile & avatar IDs:**
  - `0x7f0b1001` → `id/contact_info_security_card_layout` (note: `group_info_security_card_layout` does **not** exist in 2.27.1.71, so group fallback + 3-dot menu editor are required)
  - `0x7f0b1023` → `id/contact_photo`
  - `0x7f0b110a` → `id/conversation_contact_photo`

## 4. Critical Rules & Lessons Learned

1. **Always register hooks unconditionally, gate with live `enabled`:**
   `RemotePrefs` may still be syncing when `doHook()` runs. Never return early before registering `MenuHome` items, listeners, or framework hooks. Refresh the cached `@Volatile var enabled` on `STARTED`/`RESUMED` so hot paths stay lock-free.
2. **Always use `ContactItemListener` for Home/chat-list avatars:**
   Hooking `Unobfuscator.loadGetProfilePhotoMethod` alone only updates photo streams (e.g. `ContactInfoActivity`), NOT cached thumbnails on the Home chat list. Use `ContactItemListener.contactListeners` + `view.findViewById<ImageView>(contactPhotoId)` + circular `LruCache`. Always clear `imageView.tag = null` for recycled rows with no custom photo.
3. **Hook framework `Activity` methods directly when avoiding subclass/obfuscation issues:**
   Follow `FeatureLoader.hookErrorDialog` (`Activity::class.java.resolve().firstMethod { name = "dispatchTouchEvent"; ... }`) and filter `simpleName == "HomeActivity"`. Use screen-space `rawX`/`rawY` so `ViewPager` translation does not break swipes.
4. **Always support `UserJid`, `GroupJid`, and `Intent` `"jid"` fallback:**
   `FMessageWpp.UserJid(groupJid)` fails on groups. Fall back to `getRawString()`, `toString()`, and `activity.intent?.getStringExtra("jid")`.
5. **Optimize hot paths & bitmap memory:**
   - Precompile `Regex` objects in `companion object`.
   - Use in-memory `ConcurrentHashMap` indexes instead of disk `stat()` syscalls in list/avatar hooks.
   - Use two-pass `BitmapFactory.Options` downsampling (`inJustDecodeBounds` + `inSampleSize`) before decoding gallery photos (`1024px` save / `256px` thumb).
   - Use `@Volatile` single-entry cache for frequent per-activity touch hooks.
6. **Never swallow hook failures silently:**
   Use `log(...)` (not `logDebug(...)`) for hook setup errors so LSPosed logs show the exact cause immediately.
7. **Always launch `LockedConversationsActivity` directly before `performClick()` fallback:**
   Calling `performClick()` on a hidden/collapsed row (or climbing to its parent) can return `true` from an unrelated/no-op listener and silently abort without opening Locked Chats. Follow `CustomToolbar.kt`: call `activity.startActivity(Intent().setClassName(activity.packageName, className))` first, and only fall back to `performClick()` if `startActivity` throws.
8. **LSPatch / Integrated APK Mode:**
   When WaEnhancer is embedded directly inside WhatsApp's APK, installing a new WaEnhancer APK on top only updates the settings UI — WhatsApp keeps running the old embedded hook code until re-patched (or switched to **Local mode**).
9. **Persistent APK signing & upstream sync:**
   - Releases are signed using GitHub Actions secrets `KEY_STORE`, `KEY_STORE_PASSWORD`, `ALIAS`, `KEY_PASSWORD`. Never regenerate or delete these secrets or future APKs won't install on top of existing installs.
   - Release tags use `custom-<version>-<sha>`. Always parse commit hash via `tagName.substringAfterLast("-")`.
   - Daily `schedule:` auto-sync cron in `.github/workflows/sync-and-build.yml` is disabled so upstream merges only run manually via `workflow_dispatch` (`-X ours`), and `update_check` defaults to `false`.
10. **Startup & hot-path invariants (verified on WhatsApp `2.27.1.71`):**
   - Pass explicit string keys to `UnobfuscatorCache.get*` (never rely on `Thread.currentThread().stackTrace`).
   - Keep `v4|` compact codecs (with JSON fallback + one-time migration) and async `warmUpStrings()`.
   - Keep `GlobalResourceHooker`'s cached `addAssetPath`/`getAssets` methods + `WeakHashMap` dedup, lazy `SharedPreferencesWrapper` with `@Volatile Array`, `HideLockedChats`'s `deferSetFlags`, `HideTabs`'s direct subclass `onMeasure`, `Others.filterItems`'s sorted `IntArray`, and `CustomProfilePhoto.sanitizeKey`'s char-scan fast path.
   - `PropsHook` disables AB prop `1442` (`registerJobAnomalyDetectors` cold-start thread/detectors). AB prop `14282` (`maybeDisableRuntimeVerification`) is documented but left off by default.
   - Keep `AntiUpdater.kt` enabled so WhatsApp itself stays update-locked when desired.

## 5. Verification & Build Checklist

1. Run local checks:
   ```bash
   ./scripts/wa-context.sh verify
   ```
2. For hot-path changes, run a quick JVM micro-benchmark with `javac`/`java` to compare before vs after.
3. Push to `master` on `Itzmepromgitman/WaEnhancer` — GitHub Actions runs `sync-and-build.yml`, verifies all custom feature & optimization anchors, compiles `assembleWhatsappRelease`, and publishes a persistently signed APK release.
4. Note: Runtime testing inside WhatsApp requires a rooted device with LSPosed. When diagnosing a runtime issue, check **LSPosed → Logs** for `[Hide Locked Chats]` or `[Custom Profile Photo]`.
