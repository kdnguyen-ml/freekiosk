package com.freekiosk

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * BootLockActivity — Lightweight native Android activity that enters lock-task mode
 * immediately after boot, BEFORE React Native has a chance to load.
 *
 * Fixes #98: On low-spec devices (e.g. Nokia C210), FreeKiosk / React Native can take
 * 1-2 minutes to load. During that window the user had full access to the OS.
 * BootLockActivity is a pure Android activity (no RN dependency) so it starts in
 * under a second and locks the device right away.
 *
 * Flow:
 *   BootReceiver → BootLockActivity (instant lock-task + loading UI)
 *                     ↓  polls until MainActivity is running
 *                  finish() — lock-task persists because both activities
 *                             belong to the same whitelisted package.
 */
class BootLockActivity : Activity() {

    companion object {
        private const val TAG = "BootLockActivity"

        /** Timeout: if MainActivity hasn't taken over after this long, finish anyway. */
        private const val MAX_WAIT_MS = 120_000L  // 2 minutes

        /** How often we check whether MainActivity is alive. */
        private const val POLL_INTERVAL_MS = 1_000L  // 1 second
    }

    private val handler = Handler(Looper.getMainLooper())
    private var startTime = 0L

    /** How many times we have asked Android to start MainActivity. Diagnostics only. */
    private var launchAttempts = 0

    /** True once the boot apps have been kicked off, so retries do not relaunch them. */
    private var bootAppsStarted = false

    // ────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ────────────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Never cover a secure keyguard while the user is still locked.
        //
        // This activity draws over the keyguard and enters lock-task, so on an FBE device with a
        // PIN/pattern/password it would prevent the user from ever reaching credential entry. CE
        // storage would then stay locked, and MainActivity — not being directBootAware — would be
        // permanently unresolvable, leaving the device on "Starting kiosk…" indefinitely.
        //
        // BootReceiver already declines to start us in that case, but the decision there is made
        // from a DE flag that an older build may have written, so re-check here and bail out.
        // Once the user unlocks, BOOT_COMPLETED fires and FreeKiosk starts through the normal path.
        if (isLockedBehindSecureKeyguard()) {
            BootTrace.log(TAG, "Secure keyguard active and user still locked — finishing so the user can unlock")
            BootTrace.flush(this)
            finish()
            return
        }

        // Keep screen on & make full-screen immediately
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        // #109 fix: setContentView MUST come before hideSystemUI().
        // On Android R+, window.insetsController accesses the DecorView which
        // is only created by setContentView(). Calling hideSystemUI() first
        // caused a NullPointerException crash on boot.
        setContentView(R.layout.activity_boot_lock)
        hideSystemUI()

        BootTrace.log(TAG, "onCreate — attempting immediate lock-task")

        // Enter lock-task mode right away (Device Owner path)
        enterLockTaskIfDeviceOwner()

        startTime = System.currentTimeMillis()

        // Now launch MainActivity (React Native) in the background.
        // At LOCKED_BOOT_COMPLETED time, CE storage may still be locked and MainActivity
        // (which is NOT directBootAware) may fail to start. We catch that and retry in
        // the poll loop once CE becomes available.
        launchMainActivity()

        // Start polling — once RN is ready the MainActivity will be in the foreground
        // and we can finish().
        handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    /**
     * BootReceiver starts this activity again at BOOT_COMPLETED, after having already started it
     * at LOCKED_BOOT_COMPLETED. Because it is singleTask, that second start does not re-run
     * onCreate — it brings the existing instance back to the front, potentially on top of a
     * MainActivity that has just come up.
     *
     * Previously there was no onNewIntent at all, so the boot lock screen simply stole focus back
     * and then waited for a poll to notice. Now, if MainActivity is already running we get out of
     * its way immediately.
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (MainActivity.isRunning) {
            BootTrace.log(TAG, "onNewIntent: MainActivity already running — finishing instead of stealing focus")
            finish()
        } else {
            BootTrace.log(TAG, "onNewIntent: MainActivity not up yet — continuing to wait")
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        super.onDestroy()
        BootTrace.log(TAG, "onDestroy after $launchAttempts launch attempt(s)")
        BootTrace.flush(this)
    }

    // ────────────────────────────────────────────────────────────────────
    // Lock-task
    // ────────────────────────────────────────────────────────────────────

    /**
     * True when a secure credential is configured *and* the user has not unlocked yet — i.e. the
     * keyguard still needs the screen so CE storage can be unlocked.
     */
    private fun isLockedBehindSecureKeyguard(): Boolean {
        return try {
            val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            val userManager = getSystemService(Context.USER_SERVICE) as android.os.UserManager
            keyguard.isDeviceSecure && !userManager.isUserUnlocked
        } catch (e: Exception) {
            // If we cannot tell, prefer the historical behaviour (lock the device) — failing open
            // here would reopen the #98 window on every device.
            DebugLog.errorProduction(TAG, "Could not determine keyguard state: ${e.message}")
            false
        }
    }

    private fun enterLockTaskIfDeviceOwner() {
        try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (!dpm.isDeviceOwnerApp(packageName)) {
                DebugLog.d(TAG, "Not Device Owner — skipping lock-task")
                return
            }

            val admin = ComponentName(this, DeviceAdminReceiver::class.java)

            // Build whitelist identical to MainActivity's: FreeKiosk + external app + managed apps
            val whitelist = mutableListOf(packageName)
            whitelist.addAll(readManagedAppPackages())
            readExternalAppPackage()?.let { whitelist.add(it) }
            val unique = whitelist.distinct().toTypedArray()

            dpm.setLockTaskPackages(admin, unique)

            // Configure lock-task features from user settings, matching MainActivity /
            // AppLauncherModule. Previously this applied GLOBAL_ACTIONS only and relied on
            // MainActivity.enableKioskRestrictions() to upgrade to NOTIFICATIONS / SYSTEM_INFO.
            // In multi-app mode an external app takes the foreground at boot and MainActivity
            // stays backgrounded, so that upgrade is delayed or never applied — leaving the
            // notification panel and status bar disabled after a reboot (#191). Applying the
            // full feature set here makes them correct from the first lock-task session.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val allowPowerButton = readAsyncStorageValue("@kiosk_allow_power_button", "true") == "true"
                val allowNotifications = readAsyncStorageValue("@kiosk_allow_notifications", "false") == "true"
                val allowSystemInfo = readAsyncStorageValue("@kiosk_allow_system_info", "false") == "true"

                // GLOBAL_ACTIONS is the base (Android default; prevents Samsung audio mute).
                var features = DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
                // allowPowerButton=false means the admin wants to BLOCK the power menu.
                if (!allowPowerButton) {
                    features = features and DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS.inv()
                }
                if (allowSystemInfo) {
                    features = features or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
                }
                if (allowNotifications) {
                    features = features or DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
                    // Android requires HOME when NOTIFICATIONS is enabled.
                    features = features or DevicePolicyManager.LOCK_TASK_FEATURE_HOME
                }
                dpm.setLockTaskFeatures(admin, features)
                DebugLog.d(TAG, "Lock-task features at boot: blockPowerButton=${!allowPowerButton}, notifications=$allowNotifications, systemInfo=$allowSystemInfo (flags=$features)")
            }

            startLockTask()
            BootTrace.log(TAG, "Lock-task started with whitelist: ${unique.toList()}")
        } catch (e: Exception) {
            DebugLog.errorProduction(TAG, "Failed to enter lock-task: ${e.message}")
        }
    }

    // ────────────────────────────────────────────────────────────────────
    // Launch boot apps + MainActivity
    // ────────────────────────────────────────────────────────────────────

    private fun launchMainActivity() {
        launchAttempts++

        // MainActivity goes first. Previously the boot apps were launched before it, on the main
        // thread, with a 500ms sleep per app — delaying the thing we are actually waiting for and
        // risking an ANR. Now MainActivity is requested immediately and the boot apps follow on a
        // background thread, once.
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                         Intent.FLAG_ACTIVITY_CLEAR_TOP or
                         Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("from_boot_lock", true)
            }
            // Probe resolution explicitly before starting. If this reports NULL while the
            // manifest plainly declares MainActivity, the fault is in PackageManager's live
            // snapshot rather than in anything the app is doing — which is otherwise very hard
            // to tell apart from a launch that simply failed.
            val resolved = packageManager.resolveActivity(intent, 0)
            BootTrace.log(
                TAG,
                "resolveActivity(MainActivity) -> ${resolved?.activityInfo?.name ?: "NULL (unresolvable)"}",
            )

            startActivity(intent)
            BootTrace.log(TAG, "startActivity(MainActivity) accepted (attempt $launchAttempts)")
        } catch (e: Exception) {
            // MainActivity is NOT directBootAware; at LOCKED_BOOT_COMPLETED time, Android
            // will throw because CE storage is still locked. We'll retry in the poll loop.
            // Recorded unconditionally: this is the failure that produced a silent 2-minute hang.
            // The exception class matters — ActivityNotFoundException means Android could not
            // resolve the component at all, which is a very different fault from a SecurityException.
            BootTrace.log(
                TAG,
                "FAILED to launch MainActivity (attempt $launchAttempts): " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
        }

        if (!bootAppsStarted) {
            bootAppsStarted = true
            Thread { launchBackgroundBootApps() }.start()
        }
    }

    private fun launchBackgroundBootApps() {
        try {
            val json = readAsyncStorageValue("@kiosk_managed_apps", "[]")
            val arr = org.json.JSONArray(json)
            val pm = packageManager
            for (i in 0 until arr.length()) {
                val app = arr.getJSONObject(i)
                if (!app.optBoolean("launchOnBoot", false)) continue
                val pkg = app.getString("packageName")
                try {
                    pm.getPackageInfo(pkg, 0)
                    val launchIntent = pm.getLaunchIntentForPackage(pkg) ?: continue
                    launchIntent.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                    startActivity(launchIntent)
                    DebugLog.d(TAG, "Boot app launched: $pkg")
                    Thread.sleep(500)
                } catch (e: Exception) {
                    DebugLog.d(TAG, "Could not launch boot app $pkg: ${e.message}")
                }
            }
        } catch (e: Exception) {
            DebugLog.d(TAG, "Error launching background apps: ${e.message}")
        }
    }

    // ────────────────────────────────────────────────────────────────────
    // Polling — wait for MainActivity to be ready, then finish
    // ────────────────────────────────────────────────────────────────────

    private val pollRunnable = object : Runnable {
        private var pollCount = 0

        override fun run() {
            val elapsed = System.currentTimeMillis() - startTime
            pollCount++

            // Persist the trace as we go: external storage is usually not mounted yet when the
            // earliest events are recorded, so retry the write on every poll.
            BootTrace.flush(this@BootLockActivity)

            // Safety timeout
            if (elapsed >= MAX_WAIT_MS) {
                BootTrace.log(
                    TAG,
                    "TIMEOUT after ${elapsed}ms — MainActivity never reached onResume " +
                        "($launchAttempts launch attempts). Releasing the boot lock screen.",
                )
                BootTrace.flush(this@BootLockActivity)
                finish()
                return
            }

            // Check if MainActivity is in the foreground (React Native loaded)
            if (isMainActivityReady()) {
                BootTrace.log(TAG, "MainActivity is ready after ${elapsed}ms — finishing")
                BootTrace.flush(this@BootLockActivity)
                finish()
                return
            }

            // Retry every 5 seconds for as long as MainActivity is not up.
            //
            // This used to be gated on a one-shot `!mainActivityLaunched` flag that was set as
            // soon as startActivity() returned without throwing. That only proved the launch
            // *request* was accepted — so if MainActivity was launched once and then died
            // (crash, low-memory kill, or an unresolvable component), the flag stayed true, the
            // retry never fired again, and the device sat on "Starting kiosk…" until the timeout.
            // Keying off actual liveness means a dead MainActivity gets relaunched.
            if (pollCount % 5 == 0) {
                BootTrace.log(
                    TAG,
                    "MainActivity not up after ${elapsed}ms — retrying launch (attempt ${launchAttempts + 1})",
                )
                launchMainActivity()
            }

            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    /**
     * MainActivity is "ready" once it has actually reached onResume, which it reports via
     * [MainActivity.isRunning]. Both activities share a process, so the flag is directly readable.
     *
     * This replaces the previous heuristic `lockTaskActive && !hasWindowFocus()`, which was
     * unsound in both directions: any window stealing focus satisfied it (a runtime-permission
     * dialog, a system dialog, or one of the boot apps launched below), causing BootLockActivity
     * to finish() and release the lock screen before React Native had loaded — exactly the gap
     * #98 was meant to close.
     */
    private fun isMainActivityReady(): Boolean = MainActivity.isRunning

    // ────────────────────────────────────────────────────────────────────
    // AsyncStorage helpers (same pattern as BootReceiver — direct SQLite)
    // ────────────────────────────────────────────────────────────────────

    private fun readAsyncStorageValue(key: String, default: String): String {
        return try {
            val dbPath = getDatabasePath("RKStorage").absolutePath
            val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
            val cursor = db.rawQuery(
                "SELECT value FROM catalystLocalStorage WHERE key = ?", arrayOf(key))
            val value = if (cursor.moveToFirst()) cursor.getString(0) ?: default else default
            cursor.close()
            db.close()
            value
        } catch (e: Exception) {
            DebugLog.d(TAG, "Cannot read AsyncStorage key $key: ${e.message}")
            default
        }
    }

    private fun readManagedAppPackages(): List<String> {
        return try {
            val json = readAsyncStorageValue("@kiosk_managed_apps", "[]")
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { arr.getJSONObject(it).getString("packageName") }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun readExternalAppPackage(): String? {
        val mode = readAsyncStorageValue("@kiosk_display_mode", "webview")
        if (mode != "external_app") return null
        val pkg = readAsyncStorageValue("@kiosk_external_app_package", "")
        return pkg.ifEmpty { null }
    }

    // ────────────────────────────────────────────────────────────────────
    // System UI
    // ────────────────────────────────────────────────────────────────────

    private fun hideSystemUI() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let { ctrl ->
                    ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    ctrl.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
            }
        } catch (e: Exception) {
            DebugLog.errorProduction(TAG, "hideSystemUI failed (DecorView may not be ready): ${e.message}")
        }
    }
}
