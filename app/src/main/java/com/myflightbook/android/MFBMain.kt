/*
	MyFlightbook for Android - provides native access to MyFlightbook
	pilot's logbook
    Copyright (C) 2017-2026 MyFlightbook, LLC

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.myflightbook.android

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapsInitializer
import com.google.android.gms.maps.MapsInitializer.Renderer
import com.google.android.gms.maps.OnMapsSdkInitializedCallback
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.myflightbook.android.webservices.AuthToken
import com.myflightbook.android.webservices.MFBSoap
import com.myflightbook.android.webservices.MFBSoap.Companion.startListeningNetwork
import com.myflightbook.android.webservices.RecentFlightsSvc.Companion.clearCachedFlights
import kotlinx.coroutines.launch
import model.*
import model.GPSSim.Companion.importTelemetry
import model.MFBFlightListener.ListenerFragmentDelegate
import model.MFBLocation.Companion.getMainLocation
import model.MFBLocation.Companion.setMainLocation
import model.MFBTakeoffSpeed.takeOffSpeedIndex
import model.MFBUtil.alert
import model.Telemetry.Companion.telemetryFromURL
import java.io.IOException
import java.util.*
import androidx.core.content.edit
import com.google.android.play.agesignals.AgeSignalsAccessRequest
import com.google.android.play.agesignals.AgeSignalsManager
import com.google.android.play.agesignals.AgeSignalsManagerFactory
import com.google.android.play.agesignals.AgeSignalsRequest
import com.google.android.play.agesignals.AgeSignalsResult
import com.google.android.play.agesignals.model.AgeSignalsStatus
import com.google.android.play.agesignals.model.SignificantChangeStatus
import com.google.android.play.agesignals.testing.FakeAgeSignalsManager

class MFBMain : AppCompatActivity(), OnMapsSdkInitializedCallback {
    interface Invalidatable {
        fun invalidate()
    }

    enum class MFBTab {
        NewFlight, Aircraft, Recent, Currency, Totals, Visited, Training, Options
    }

    class MFBTabAdapter(f: FragmentActivity?) : FragmentStateAdapter(f!!) {
        // Return a NEW fragment instance in createFragment(int)
        override fun createFragment(position: Int): Fragment {
            return when (MFBTab.entries[position]) {
                MFBTab.NewFlight -> ActNewFlight()
                MFBTab.Aircraft -> ActAircraft()
                MFBTab.Recent -> ActRecentsWS()
                MFBTab.Currency -> ActCurrency()
                MFBTab.Totals -> ActTotals()
                MFBTab.Visited -> ActVisitedAirports()
                MFBTab.Training -> ActTraining()
                MFBTab.Options -> ActOptions()
            }
        }

        override fun getItemCount(): Int {
            return 8
        }
    }

    private var mPrefs: SharedPreferences? = null
    private var mLastVacuum: Long = 0 // ms of last vacuum
    private var mViewPager: ViewPager2? = null
    private var mLastTabIndex = -1

    private fun importTelemetry(uri: Uri?) {
        if (uri == null)
            return
        val act = this as Activity
        lifecycleScope.launch {
            ActMFBForm.doAsync<MFBSoap, LogbookEntry?>(
                act,
                MFBSoap(),
                getString(R.string.telemetryImportProgress),
                { s, _ ->
                    try {
                        val t = telemetryFromURL(uri, act)
                        if (t == null) null else importTelemetry(act, t, uri)
                    } catch (ex: IOException) {
                        s.lastError = ex.message ?: getString(R.string.telemetryCantIdentify)
                        null
                    }
                },
                {
                    s, result ->
                    when {
                        result == null -> alert(act, getString(R.string.txtError), s.lastError)
                        result.szError.isNotEmpty() -> alert(act, getString(R.string.txtError), result.szError)
                        else -> {
                            clearCachedFlights()
                            alert(act, getString(R.string.txtSuccess), getString(R.string.telemetryImportSuccessful))
                        }
                    }
                    // clear the URL from the intent.
                    val i = act.intent
                    if (i != null) i.data = null
                    mViewPager!!.currentItem = MFBTab.Recent.ordinal
                }
            )
        }
    }

    // The database helpers are process-wide singletons and are deliberately never closed.  Other components
    // (the GPS service writing LocSamples, background coroutines, other activities) use them independently of this
    // activity's lifecycle, so closing (or replacing) them here while one of those holds a connection would leave a
    // second connection pool open on the same file - which shows up as SQLITE_BUSY on "PRAGMA journal_mode" when the
    // next caller re-opens it.  Android reclaims the connections when the process dies.
    private fun initDB(fRetryOnFailure: Boolean) {
        if (mDBHelper == null) {
            val helper = DataBaseHelper(
                applicationContext, DataBaseHelper.DB_NAME_MAIN,
                MFBConstants.DB_VERSION_MAIN
            )
            try {
                helper.createDataBase()
                helper.writableDatabase // force any upgrade; leave it open.
                mDBHelper = helper
            } catch (_: Error) {
                mDBHelper = helper
                alert(
                    this, getString(R.string.txtError),
                    getString(R.string.errMainDBFailure)
                )
            } catch (_: SQLiteReadOnlyDatabaseException) {
                // shouldn't happen, but does due to lollipop bug
                if (fRetryOnFailure) initDB(false) else mDBHelper = helper
            }
        }
        if (mDBHelperAirports == null) {
            val helper = DataBaseHelper(
                applicationContext,
                DataBaseHelper.DB_NAME_AIRPORTS, MFBConstants.DB_VERSION_AIRPORTS
            )
            try {
                helper.createDataBase()
                helper.writableDatabase // force any upgrade; leave it open.
                mDBHelperAirports = helper
            } catch (_: Error) {
                mDBHelperAirports = helper
                alert(
                    this, getString(R.string.txtError),
                    getString(R.string.errAirportDBFailure)
                )
            } catch (_: SQLiteReadOnlyDatabaseException) {
                // shouldn't happen, but does due to lollipop bug
                if (fRetryOnFailure) initDB(false) else mDBHelperAirports = helper
            }
        }
    }

    //  Called when the activity is first created. */
    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapsInitializer.initialize(applicationContext, Renderer.LATEST, this)
        Log.v(MFBConstants.LOG_TAG, "onCreate: about to install splash screen")

        installSplashScreen()
        // Must come after installSplashScreen(), which switches from the splash theme to MFBTheme. See MFBApplication.
        enableEdgeToEdge()

        Log.v(MFBConstants.LOG_TAG, "onCreate: start listening network")
        // Start listening to network change events
        startListeningNetwork(applicationContext)

        // get cached auth credentials; restore state prior to restoring location.
        mPrefs = getPreferences(MODE_PRIVATE)

        // TOTALLY MESSED UP
        // WebView screws up night mode, but this code, for some reason, fixes it
        // see https://stackoverflow.com/questions/44035654/broken-colors-in-daynight-theme-after-loading-admob-firebase-ad
        val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightMode != Configuration.UI_MODE_NIGHT_NO) WebView(this)
        // Night mode is set once in MFBApplication.onCreate, before any activity exists.  Setting it here (after
        // super.onCreate) could recreate this activity mid-restore and corrupt ViewPager2/fragment state.
        setContentView(R.layout.main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.tab_layout)) { view, insets ->
            val statusBarHeight = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(0, statusBarHeight, 0, 0)
            insets
        }
        appResources = resources
        appFilesPath = filesDir.absolutePath

        // Get the version name/code for crash reports
        try {
            val packageInfo =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                else
                    packageManager.getPackageInfo(packageName, 0)
            versionName = packageInfo.versionName ?: "Unknown"
            versionCode =
                packageInfo.longVersionCode
        } catch (e: PackageManager.NameNotFoundException) {
            Log.e(MFBConstants.LOG_TAG, Log.getStackTraceString(e))
        }
        Log.v(MFBConstants.LOG_TAG, "onCreate: about to initialize database")
        initDB(true)
        Log.v(MFBConstants.LOG_TAG, "onCreate: restore state")
        restoreState()

        // set up for web services
        AuthToken.APPTOKEN = getString(R.string.WebServiceKey)
        Log.v(MFBConstants.LOG_TAG, "onCreate: set custom handler and send error reports")
        val ceh = CustomExceptionHandler(
            cacheDir.absolutePath,
            String.format(MFBConstants.URI_CRASH_REPORT, MFBConstants.szIP),
            AuthToken.APPTOKEN
        )
        Thread.setDefaultUncaughtExceptionHandler(ceh)
        ceh.sendPendingReports()
        Log.v(MFBConstants.LOG_TAG, "onCreate: set up tabs")

        val vp = findViewById<ViewPager2>(R.id.pager)
        mViewPager = vp
        vp.offscreenPageLimit = MFBTab.entries.size
        vp.adapter = MFBTabAdapter(this)
        vp.isUserInputEnabled = false
        val tabLayout = findViewById<TabLayout>(R.id.tab_layout)
        TabLayoutMediator(
            tabLayout,
            vp
        ) { tab: TabLayout.Tab, position: Int ->
            when (MFBTab.entries[position]) {
                MFBTab.NewFlight -> {
                    tab.setContentDescription(R.string.tabNewFlight)
                    tab.setText(R.string.tabNewFlight)
                    tab.setIcon(R.drawable.ic_tab_newflight)
                }
                MFBTab.Recent -> {
                    tab.setContentDescription(R.string.tabRecent)
                    tab.setText(R.string.tabRecent)
                    tab.setIcon(R.drawable.ic_tab_recents)
                }
                MFBTab.Aircraft -> {
                    tab.setContentDescription(R.string.tabAircraft)
                    tab.setText(R.string.tabAircraft)
                    tab.setIcon(R.drawable.ic_tab_aircraft)
                }
                MFBTab.Totals -> {
                    tab.setContentDescription(R.string.tabTotals)
                    tab.setText(R.string.tabTotals)
                    tab.setIcon(R.drawable.ic_tab_totals)
                }
                MFBTab.Currency -> {
                    tab.setContentDescription(R.string.tabCurrency)
                    tab.setText(R.string.tabCurrency)
                    tab.setIcon(R.drawable.ic_tab_currency)
                }
                MFBTab.Visited -> {
                    tab.setContentDescription(R.string.tabVisited)
                    tab.setText(R.string.tabVisited)
                    tab.setIcon(R.drawable.ic_tab_visitedairport)
                }
                MFBTab.Training -> {
                    tab.setContentDescription(R.string.tabTraining)
                    tab.setText(R.string.tabTraining)
                    tab.setIcon(R.drawable.ic_tab_training)
                }
                MFBTab.Options -> {
                    tab.setContentDescription(R.string.tabProfile)
                    tab.setText(R.string.tabProfile)
                    tab.setIcon(R.drawable.ic_tab_profile)
                }
            }
            tab.tabLabelVisibility = TabLayout.TAB_LABEL_VISIBILITY_LABELED
        }.attach()
        val auth = AuthToken()
        if (!auth.hasValidCache() || mLastTabIndex < 0 || mLastTabIndex >= MFBTab.entries.size) vp.currentItem =
            MFBTab.Options.ordinal else vp.currentItem = mLastTabIndex
        Log.v(MFBConstants.LOG_TAG, "onCreate: vacuum database")
        // Periodically (every 7 days) vacuum (compact) the database.
        val t = Date().time
        if (t - mLastVacuum > 1000 * 3600 * 24 * 7) {
            val db = mDBHelper!!.writableDatabase
            try {
                Log.w(MFBConstants.LOG_TAG, "running VACUUM command")
                db.execSQL("VACUUM")
                mLastVacuum = t
            } catch (e: Exception) {
                Log.e(MFBConstants.LOG_TAG, "VACUUM failed: " + e.localizedMessage)
            }
        }
        Log.v(MFBConstants.LOG_TAG, "onCreate: handle any new intent")
        onNewIntent(intent)
        Log.v(MFBConstants.LOG_TAG, "onCreate: set up GPS")
        // Set up the GPS service, but don't start it until OnResume
        if (getMainLocation() == null) setMainLocation(MFBLocation(this, false))
        Log.v(MFBConstants.LOG_TAG, "onCreate: set up age signals")
        setUpAgeSignals()
        Log.v(MFBConstants.LOG_TAG, "onCreate: finished")
    }

    private fun setUpAgeSignals() {

        // Create an instance of a manager
        var ageSignalsManager : AgeSignalsManager

        if (MFBConstants.IS_DEBUG) {
            ageSignalsManager = FakeAgeSignalsManager()
            val fakeSupervisedUser =
                AgeSignalsResult.builder()
                    // 1. Updated status field name and enum mapping
                    .setSignificantChangeStatus(SignificantChangeStatus.DECLINED)
                    .setAgeLower(13)
                    .setAgeUpper(17)
                    .setInstallId("fake_install_id")
                    .build()
            ageSignalsManager.setNextAgeSignalsResult(fakeSupervisedUser)
        } else {
            ageSignalsManager = AgeSignalsManagerFactory.create(applicationContext)
        }

        // 2. Request explicit access before checking signals
        ageSignalsManager
            .requestAgeSignalsAccess(
                AgeSignalsAccessRequest.builder().setActivity(this).build()
            ) // 'this' refers to your current Activity
            .addOnSuccessListener { accessResult ->
                // Only proceed to check age signals if status is SHARED
                if (accessResult.ageSignalsStatus() == AgeSignalsStatus.SHARED) {

                    ageSignalsManager
                        .checkAgeSignals(AgeSignalsRequest.builder().build())
                        .addOnSuccessListener { ageSignalsResult ->
                            // 3. Evaluate results using the new significantChangeStatus enum
                            val status = ageSignalsResult.significantChangeStatus()
                            val lowerAge = ageSignalsResult.ageLower() ?: 18

                            if (status == SignificantChangeStatus.DECLINED ||
                                ((status == SignificantChangeStatus.PENDING) && lowerAge < 16)) {

                                AuthToken.signOut()
                                PackAndGo(applicationContext).clearPackedData()
                                invalidateAll()
                                AuthToken.isDeniedAgeGate = true
                                mViewPager?.currentItem = MFBTab.Options.ordinal
                            }
                        }
                }
                /*
                else if (accessResult.ageSignalsStatus() == AgeSignalsStatus.VERIFICATION_REQUIRED) {
                    // Optional: The user needs to verify their age directly in the Play Store app
                } else {
                    // Status is NOT_SHARED: Handle fallback restrictions for unshared ages
                }
                 */
            }
            .addOnFailureListener { e ->
                Log.e(MFBConstants.LOG_TAG, Log.getStackTraceString(e))
            }
    }

    override fun onMapsSdkInitialized(renderer: Renderer) {
        when (renderer) {
            Renderer.LATEST -> Log.d(MFBConstants.LOG_TAG, "The latest version of the renderer is used.")
            Renderer.LEGACY -> Log.d(MFBConstants.LOG_TAG, "The legacy version of the renderer is used.")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRequestedTelemetry(intent)

        // handle shortcuts
        val szAction = intent.action
        if (szAction != null) {
            when (szAction) {
                ACTION_VIEW_CURRENCY -> {
                    mLastTabIndex = MFBTab.Currency.ordinal
                    mViewPager!!.currentItem = mLastTabIndex
                }
                ACTION_VIEW_TOTALS -> {
                    mLastTabIndex = MFBTab.Totals.ordinal
                    mViewPager!!.currentItem = mLastTabIndex
                }
                ACTION_VIEW_CURRENT -> {
                    mLastTabIndex = MFBTab.NewFlight.ordinal
                    mViewPager!!.currentItem = mLastTabIndex
                }
                ACTION_START_ENGINE, ACTION_STOP_ENGINE, ACTION_PAUSE_FLIGHT, ACTION_RESUME_FLIGHT -> {
                    mLastTabIndex = MFBTab.NewFlight.ordinal
                    mViewPager!!.currentItem = mLastTabIndex
                    if (newFlightListener!!.delegate != null) performActionForListener(szAction) else pendingAction =
                        szAction
                }
                else -> pendingAction = szAction
            }
        }
    }

    private fun openRequestedTelemetry(i: Intent?) {
        if (i != null) {
            val uri = i.data
            if (uri != null) {
                AlertDialog.Builder(this, R.style.MFBDialog)
                    .setIcon(android.R.drawable.ic_dialog_alert)
                    .setTitle(R.string.lblConfirm)
                    .setMessage(R.string.telemetryImportPrompt)
                    .setPositiveButton(R.string.lblOK) { _: DialogInterface?, _: Int -> importTelemetry(uri) }
                    .setNegativeButton(R.string.lblCancel, null)
                    .show()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>, grantResults: IntArray
    ) {
        if (requestCode == PERMISSION_REQUEST_READ) {
            if (grantResults.size == 1 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openRequestedTelemetry(intent)
            }
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    private fun setDynamicShortcuts() {
        // 5 possible dynamic shortcuts:
        // Start/stop engine
        // Block In/Out
        // puase/play.
        // If engine is not started, only show start.
        // if engine is started, show stop and pause/play
        val shortcutManager = getSystemService(
            ShortcutManager::class.java
        )
        if (shortcutManager != null && getMainLocation() != null) {
            val lst = ArrayList<ShortcutInfo>()
            val fPaused: Boolean = ActNewFlight.fPaused
            val le = newFlightListener!!.getInProgressFlight(this)
            // 3 possible states:
            // a) a flight is in progress - offer stop engine, block in, and pause/play
            // b) a flight indicates finished - offer current flight
            // c) a flight indicates unstarted - offer start engine, block out
            if (newFlightListener!!.shouldKeepListening()) {
                // Flight could be in progress - offer engine stop and block in and pause/resume
                lst.add(
                    ShortcutInfo.Builder(this, "stopEngine")
                        .setShortLabel(getString(R.string.shortcutStopEngine))
                        .setLongLabel(getString(R.string.shortcutStopEngine))
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_action_stop))
                        .setIntent(
                            Intent(this, MFBMain::class.java).setAction(
                                ACTION_STOP_ENGINE
                            )
                        )
                        .build()
                )
                lst.add(
                    ShortcutInfo.Builder(this, "blockIn")
                        .setShortLabel(getString(R.string.lblBlockIn))
                        .setLongLabel(getString(R.string.lblBlockIn))
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_action_stop))
                        .setIntent(
                            Intent(this, MFBMain::class.java).setAction(
                                ACTION_BLOCK_IN
                            )
                        )
                        .build()
                )
                if (fPaused) lst.add(
                    ShortcutInfo.Builder(this, "resume")
                        .setShortLabel(getString(R.string.shortcutResume))
                        .setLongLabel(getString(R.string.shortcutResume))
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_action_play))
                        .setIntent(
                            Intent(this, MFBMain::class.java).setAction(
                                ACTION_RESUME_FLIGHT
                            )
                        )
                        .build()
                ) else lst.add(
                    ShortcutInfo.Builder(this, "pause")
                        .setShortLabel(getString(R.string.shortcutPause))
                        .setLongLabel(getString(R.string.shortcutPause))
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_action_pause))
                        .setIntent(
                            Intent(this, MFBMain::class.java).setAction(
                                ACTION_PAUSE_FLIGHT
                            )
                        )
                        .build()
                )
            } else if (le.isKnownEngineEnd || le.isKnownBlockIn) {
                // Flight is ready for submission
                lst.add(
                    ShortcutInfo.Builder(this, "viewCurrent")
                        .setShortLabel(getString(R.string.shortcutCurrentFlight))
                        .setLongLabel(getString(R.string.shortcutCurrentFlight))
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_tab_newflight))
                        .setIntent(Intent(this, MFBMain::class.java).setAction(ACTION_VIEW_CURRENT))
                        .build()
                )
            } else {
                // Flight is waiting to be started
                lst.add(
                ShortcutInfo.Builder(this, "startEngine")
                    .setShortLabel(getString(R.string.shortcutStartEngine))
                    .setLongLabel(getString(R.string.shortcutStartEngine))
                    .setIcon(Icon.createWithResource(this, R.drawable.ic_action_play))
                    .setIntent(Intent(this, MFBMain::class.java).setAction(ACTION_START_ENGINE))
                    .build()
            )
                lst.add(
                    ShortcutInfo.Builder(this, "blockOut")
                        .setShortLabel(getString(R.string.lblBlockOut))
                        .setLongLabel(getString(R.string.lblBlockOut))
                        .setIcon(Icon.createWithResource(this, R.drawable.ic_action_play))
                        .setIntent(
                            Intent(this, MFBMain::class.java).setAction(
                                ACTION_BLOCK_OUT
                            )
                        )
                        .build()
                )
            }

            // Now add Currency and Totals regardless
            lst.add(
                ShortcutInfo.Builder(this, "currency")
                    .setShortLabel(getString(R.string.shortcutCurrency))
                    .setLongLabel(getString(R.string.shortcutCurrency))
                    .setIcon(Icon.createWithResource(this, R.drawable.currency))
                    .setIntent(
                        Intent(
                            this,
                            MFBMain::class.java
                        ).setAction(ACTION_VIEW_CURRENCY)
                    )
                    .build()
            )
            lst.add(
                ShortcutInfo.Builder(this, "totals")
                    .setShortLabel(getString(R.string.shortcutTotals))
                    .setLongLabel(getString(R.string.shortcutTotals))
                    .setIcon(Icon.createWithResource(this, R.drawable.totals))
                    .setIntent(Intent(this, MFBMain::class.java).setAction(ACTION_VIEW_TOTALS))
                    .build()
            )
            shortcutManager.dynamicShortcuts = lst
        }
    }

    private var fIsPaused = false
    override fun onPause() {
        fIsPaused = true
        if (getMainLocation() != null) {
            // stop listening we aren't supposed to stay awake.
            if (!newFlightListener!!.shouldKeepListening()) getMainLocation()!!
                .stopListening(this)
        }

        // Note: do NOT close the DB here - it's shared process-wide (see initDB).
        setDynamicShortcuts()

        val appWidgetManager = AppWidgetManager.getInstance(this)
        val currencyAppWidget = ComponentName(this, CurrencyWidgetProvider::class.java)
        val totalsAppWidget = ComponentName(this, TotalsWidgetProvider::class.java)
        val currAppWidgetIds = appWidgetManager.getAppWidgetIds(currencyAppWidget)
        val totalsAppWidgetIds = appWidgetManager.getAppWidgetIds(totalsAppWidget)

        if (currAppWidgetIds.any()) {
            val updateIntent = Intent()
            updateIntent.setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .setClassName(/* TODO: provide the application ID. For example: */ packageName,
                    "com.myflightbook.android.CurrencyWidgetProvider"
                )
            updateIntent.putExtra(CurrencyWidgetProvider.WIDGET_IDS_KEY, currAppWidgetIds)
            sendBroadcast(updateIntent)
        }

        if (totalsAppWidgetIds.any()) {
            val updateIntent = Intent()
            updateIntent.setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .setClassName(/* TODO: provide the application ID. For example: */ packageName,
                    "com.myflightbook.android.CurrencyWidgetProvider"
                )
            updateIntent.putExtra(TotalsWidgetProvider.WIDGET_IDS_KEY, totalsAppWidgetIds)
            sendBroadcast(updateIntent)
        }

        super.onPause()
    }

    private fun resumeGPS() {
        if (fIsPaused) return
        if (getMainLocation() == null) setMainLocation(MFBLocation(this, true))
        if (getMainLocation() != null) getMainLocation()!!.startListening(this)
    }

    override fun onResume() {
        super.onResume()
        Log.v(MFBConstants.LOG_TAG, "onResume: refresh authorization token, if needed")
        fIsPaused = false

        // check to see if we need to refresh auth.
        // a) if we're already signed in, just go to the last tab.
        // b) if we're not already signed in or need a refresh, refresh as necessary
        // c) else, just go to the options tab to sign in from there.
        refreshAuthToken(AuthToken())
        Log.v(MFBConstants.LOG_TAG, "onResume: start listening to GPS")
        // GPS service is now started with startService() (see MFBLocation.startActiveService), so there's no
        // startForeground() deadline to race and no need to delay this.
        // Note that ActNewFlight will initialize the GPS as needed, so this call may be a no-op.
        resumeGPS()
        Log.v(MFBConstants.LOG_TAG, "onResume: finished")
    }

    override fun onDestroy() {
        super.onDestroy()
        // Note: do NOT close the DB's here - they're shared process-wide (see initDB).
    }

    private fun refreshAuthToken(auth : AuthToken) {
        val act = this as Activity
        lifecycleScope.launch {
            ActMFBForm.doAsync<AuthToken, Any?>(
                act,
                auth,
                null,
                { s, _ -> s.refreshAuthorization(act) },
                { _, _ -> }
            )
        }
    }

    private fun restoreState() {
        try {
            AuthToken.m_szAuthToken = mPrefs!!.getString(M_KEY_SZAUTHTOKEN, "")
            AuthToken.m_szEmail = mPrefs!!.getString(M_KEY_SZUSER, "")!!
            AuthToken.m_szPass = mPrefs!!.getString(M_KEY_SZPASS, "")!!
            MFBLocation.fPrefAutoDetect = mPrefs!!.getBoolean(M_KEYS_FAUTODETECT, false)
            MFBLocation.fPrefRecordFlight = mPrefs!!.getBoolean(M_KEY_FRECORDFLIGHT, false)
            MFBLocation.fPrefRecordFlightHighRes = mPrefs!!.getBoolean(M_KEY_FRECORDHIRES, false)
            MFBLocation.fPrefUseSimulatorGPSService = mPrefs!!.getBoolean(M_KEY_USESIMGPS, false)
            MFBLocation.fPrefAutoFillHobbs = MFBLocation.AutoFillOptions.entries[mPrefs!!.getInt(
                M_KEYS_AUTOHOBBS, 0
            )]
            MFBLocation.fPrefAutoFillTime = MFBLocation.AutoFillOptions.entries[mPrefs!!.getInt(
                M_KEYS_AUTOTIME, 0
            )]
            MFBLocation.fPrefRoundNearestTenth = mPrefs!!.getBoolean(M_KEYS_FROUND_TO_TENTH, false)
            MFBLocation.IsFlying =
                MFBLocation.IsFlying || mPrefs!!.getBoolean(M_KEYS_IS_FLYING, false)
            MFBLocation.IsRecording = MFBLocation.IsRecording || mPrefs!!.getBoolean(
                M_KEYS_IS_RECORDING, false
            )
            MFBLocation.HasPendingLanding = mPrefs!!.getBoolean(M_KEYS_HAS_PENDING_FS_LANDING, false)
            MFBLocation.NightPref = MFBLocation.NightCriteria.entries[mPrefs!!.getInt(
                M_KEYS_NIGHT_FLIGHT_OPTION, MFBLocation.NightCriteria.EndOfCivilTwilight.ordinal
            )]
            MFBLocation.NightLandingPref =
                MFBLocation.NightLandingCriteria.entries[mPrefs!!.getInt(
                    M_KEYS_NIGHT_LANDING_OPTION, MFBLocation.NightLandingCriteria.SunsetPlus60.ordinal
                )]
            Airport.fPrefIncludeHeliports = mPrefs!!.getBoolean(M_KEYS_FHELIPORTS, false)
            DecimalEdit.DefaultHHMM = mPrefs!!.getBoolean(M_KEYS_FUSEHHMM, false)
            DlgDatePicker.fUseLocalTime = mPrefs!!.getBoolean(M_KEYS_FUSELOCAL, false)
            ActRecentsWS.fShowFlightImages = mPrefs!!.getBoolean(M_KEYS_SHOW_FLIGHT_IMAGES, true)
            ActRecentsWS.flightDetail = ActRecentsWS.FlightDetail.entries[mPrefs!!.getInt(
                M_KEYS_SHOW_FLIGHT_TIMES, 0
            )]
            ActOptions.speedUnits =
                ActOptions.SpeedUnits.entries[mPrefs!!.getInt(M_KEYS_SPEED_UNITS, 0)]
            ActOptions.altitudeUnits = ActOptions.AltitudeUnits.entries[mPrefs!!.getInt(
                M_KEYS_ALT_UNITS, 0
            )]

            ActFlightMap.RouteColor = mPrefs!!.getInt(M_KEYS_ROUTE_COLOR, Color.BLUE)
            ActFlightMap.PathColor = mPrefs!!.getInt(M_KEYS_PATH_COLOR, Color.RED)
            ActFlightMap.MapType = mPrefs!!.getInt(M_KEYS_MAP_TYPE, GoogleMap.MAP_TYPE_SATELLITE)

            ActNewFlight.fShowTach = mPrefs!!.getBoolean(ActNewFlight.PREF_KEY_SHOW_TACH, false)
            ActNewFlight.fShowHobbs = mPrefs!!.getBoolean(ActNewFlight.PREF_KEY_SHOW_HOBBS, true)
            ActNewFlight.fShowEngine = mPrefs!!.getBoolean(ActNewFlight.PREF_KEY_SHOW_ENGINE, true)
            ActNewFlight.fShowBlock = mPrefs!!.getBoolean(ActNewFlight.PREF_KEY_SHOW_BLOCK, false)
            ActNewFlight.fShowFlight = mPrefs!!.getBoolean(ActNewFlight.PREF_KEY_SHOW_FLIGHT, true)

            mLastTabIndex = mPrefs!!.getInt(M_KEYS_LAST_TAB, 0)
            mLastVacuum = mPrefs!!.getLong(M_TIME_OF_LAST_VACUUM, Date().time)
            takeOffSpeedIndex = mPrefs!!.getInt(M_KEYS_TO_SPEED, MFBTakeoffSpeed.DEFAULT_TAKEOFF_INDEX)
        } catch (e: Exception) {
            Log.e(MFBConstants.LOG_TAG, Log.getStackTraceString(e))
        }
    }

    private fun saveState() {
        // Save UI state changes to the savedInstanceState.
        // This bundle will be passed to onCreate if the process is
        // killed and restarted.
        mPrefs!!.edit {
            putString(M_KEY_SZAUTHTOKEN, AuthToken.m_szAuthToken)
            putString(M_KEY_SZUSER, AuthToken.m_szEmail)
            putString(M_KEY_SZPASS, AuthToken.m_szPass)
            putBoolean(M_KEYS_FAUTODETECT, MFBLocation.fPrefAutoDetect)
            putBoolean(M_KEY_FRECORDFLIGHT, MFBLocation.fPrefRecordFlight)
            putBoolean(M_KEY_FRECORDHIRES, MFBLocation.fPrefRecordFlightHighRes)
            putBoolean(M_KEY_USESIMGPS, MFBLocation.fPrefUseSimulatorGPSService)
            putInt(M_KEYS_AUTOHOBBS, MFBLocation.fPrefAutoFillHobbs.ordinal)
            putInt(M_KEYS_AUTOTIME, MFBLocation.fPrefAutoFillTime.ordinal)
            putBoolean(M_KEYS_FROUND_TO_TENTH, MFBLocation.fPrefRoundNearestTenth)
            putBoolean(M_KEYS_IS_FLYING, MFBLocation.IsFlying)
            putBoolean(M_KEYS_IS_RECORDING, MFBLocation.IsRecording)
            putBoolean(M_KEYS_HAS_PENDING_FS_LANDING, MFBLocation.HasPendingLanding)
            putInt(M_KEYS_NIGHT_FLIGHT_OPTION, MFBLocation.NightPref.ordinal)
            putInt(M_KEYS_NIGHT_LANDING_OPTION, MFBLocation.NightLandingPref.ordinal)
            putBoolean(M_KEYS_FHELIPORTS, Airport.fPrefIncludeHeliports)
            putBoolean(M_KEYS_FUSEHHMM, DecimalEdit.DefaultHHMM)
            putBoolean(M_KEYS_FUSELOCAL, DlgDatePicker.fUseLocalTime)
            putInt(M_KEYS_NIGHT_MODE, NightModePref)
            putBoolean(M_KEYS_SHOW_FLIGHT_IMAGES, ActRecentsWS.fShowFlightImages)
            putInt(M_KEYS_SHOW_FLIGHT_TIMES, ActRecentsWS.flightDetail.ordinal)
            putInt(M_KEYS_ALT_UNITS, ActOptions.altitudeUnits.ordinal)
            putInt(M_KEYS_SPEED_UNITS, ActOptions.speedUnits.ordinal)
            putInt(M_KEYS_LAST_TAB, mViewPager!!.currentItem.also { mLastTabIndex = it })
            putLong(M_TIME_OF_LAST_VACUUM, mLastVacuum)
            putInt(M_KEYS_TO_SPEED, takeOffSpeedIndex)

            putInt(M_KEYS_ROUTE_COLOR, ActFlightMap.RouteColor)
            putInt(M_KEYS_PATH_COLOR, ActFlightMap.PathColor)
            putInt(M_KEYS_MAP_TYPE, ActFlightMap.MapType)

            putBoolean(ActNewFlight.PREF_KEY_SHOW_TACH, ActNewFlight.fShowTach)
            putBoolean(ActNewFlight.PREF_KEY_SHOW_HOBBS, ActNewFlight.fShowHobbs)
            putBoolean(ActNewFlight.PREF_KEY_SHOW_ENGINE, ActNewFlight.fShowEngine)
            putBoolean(ActNewFlight.PREF_KEY_SHOW_BLOCK, ActNewFlight.fShowBlock)
            putBoolean(ActNewFlight.PREF_KEY_SHOW_FLIGHT, ActNewFlight.fShowFlight)

        }
    }

    public override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveState()
    }

    public override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        restoreState()
    }

    companion object {
        /**
         * When Android kills the process while a secondary activity (FragmentHostActivity, ActFlightMap, etc.) is on top,
         * it later recreates ONLY that activity - MFBMain.onCreate never runs, so the databases, auth token, preferences,
         * and other process-wide state it sets up are missing.  Such an activity also can't rebuild its own state, since
         * that was handed over in memory (e.g., the flight passed via ActRecentsWS.VIEWEXISTINGFLIGHT).
         * Secondary activities call this at the top of onCreate; if it returns true, they must call super.onCreate(null)
         * (discarding the stale fragment state) and return immediately.  We restart the app from MFBMain instead.
         */
        fun restartIfProcessWasKilled(a: Activity, savedInstanceState: Bundle?): Boolean {
            if (savedInstanceState == null || mDBHelper != null) return false
            Log.w(MFBConstants.LOG_TAG, "${a.javaClass.simpleName} restored without MFBMain - restarting app")
            a.startActivity(
                Intent(a, MFBMain::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            a.finish()
            return true
        }

        private val rgNotifyDataChanged = ArrayList<Invalidatable>()
        private val rgNotifyResetAll = ArrayList<Invalidatable>()

        // preferences keys.
        private const val M_KEY_SZUSER = "username"
        private const val M_KEY_SZPASS = "password"
        private const val M_KEY_SZAUTHTOKEN = "authtoken"
        private const val M_KEY_FRECORDFLIGHT = "recordflight"
        private const val M_KEY_FRECORDHIRES = "recordFlightHighRes"
        private const val M_KEY_USESIMGPS = "useSimulatorGPS"
        private const val M_KEYS_FAUTODETECT = "autodetect"
        private const val M_KEYS_FHELIPORTS = "heliports"
        private const val M_KEYS_FROUND_TO_TENTH = "roundnearesttenth"
        private const val M_KEYS_AUTOHOBBS = "autohobbs"
        private const val M_KEYS_AUTOTIME = "autotime"
        private const val M_KEYS_FUSEHHMM = "UseHHMM"
        private const val M_KEYS_FUSELOCAL = "UseLocalTime"
        private const val M_KEYS_LAST_TAB = "lastTab3"
        private const val M_KEYS_SHOW_FLIGHT_IMAGES = "showFlightImages"
        private const val M_KEYS_SHOW_FLIGHT_TIMES = "showFlightTimes2"
        private const val M_KEYS_SPEED_UNITS = "speedUnits"
        private const val M_KEYS_ALT_UNITS = "altUnits"
        private const val M_KEYS_IS_FLYING = "isFlying"
        private const val M_KEYS_IS_RECORDING = "isRecording"
        private const val M_KEYS_HAS_PENDING_FS_LANDING = "hasPendingLanding"
        private const val M_KEYS_TO_SPEED = "takeoffspeed"
        private const val M_KEYS_NIGHT_FLIGHT_OPTION = "nightFlightOption"
        private const val M_KEYS_NIGHT_LANDING_OPTION = "nightLandingOption"
        internal const val M_KEYS_NIGHT_MODE = "nightModeOption"
        private const val M_KEYS_ROUTE_COLOR = "routeColor"
        private const val M_KEYS_PATH_COLOR = "pathColor"
        private const val M_KEYS_MAP_TYPE = "mapType"
        var NightModePref = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        private const val M_TIME_OF_LAST_VACUUM = "LastVacuum"
        var mDBHelper: DataBaseHelper? = null
        var mDBHelperAirports: DataBaseHelper? = null
        private var m_FlightEventListener: MFBFlightListener? = null
        var versionName = ""
        var versionCode = 0L
        const val ACTION_VIEW_CURRENCY = "com.myflightbook.android.VIEWCURRENCY"
        const val ACTION_VIEW_TOTALS = "com.myflightbook.android.VIEWTOTALS"
        private const val ACTION_VIEW_CURRENT = "com.myflightbook.android.VIEWCURRENT"
        private const val ACTION_START_ENGINE = "com.myflightbook.android.STARTENGINE"
        private const val ACTION_STOP_ENGINE = "com.myflightbook.android.STOPENGINE"
        private const val ACTION_BLOCK_OUT = "com.myflightbook.android.BLOCKOUT"
        private const val ACTION_BLOCK_IN = "com.myflightbook.android.BLOCKIN"
        private const val ACTION_PAUSE_FLIGHT = "com.myflightbook.android.PAUSEFLIGHT"
        private const val ACTION_RESUME_FLIGHT = "com.myflightbook.android.RESUMEFLIGHT"
        private var pendingAction: String? = null
        var appResources: Resources? = null
            private set

        fun getResourceString(id: Int): String {
            return if (appResources == null) "" else appResources!!.getString(id)
        }

        var appFilesPath: String? = null
            private set
        private const val PERMISSION_REQUEST_READ = 3385
        fun hasMaps(): Boolean {
            return try {
                // hide the view button if Maps aren't available; if they are available,
                // then hide the button if this is not a new flight.
                Class.forName("com.google.android.gms.maps.MapFragment")
                true
            } catch (_: Exception) {
                false
            }
        }

        val newFlightListener: MFBFlightListener?
            get() {
                if (m_FlightEventListener == null) m_FlightEventListener = MFBFlightListener()
                return m_FlightEventListener
            }

        private fun performActionForListener(action: String?) {
            val d = newFlightListener!!.delegate ?: return
            when (action) {
                ACTION_PAUSE_FLIGHT, ACTION_RESUME_FLIGHT -> d.togglePausePlay()
                ACTION_START_ENGINE -> d.startEngine()
                ACTION_STOP_ENGINE -> d.stopEngine()
                ACTION_BLOCK_IN -> d.blockIn()
                ACTION_BLOCK_OUT -> d.blockOut()
            }
        }

        fun setInProgressFlightActivity(c: Context?, d: ListenerFragmentDelegate?) {
            val fl = newFlightListener!!.setDelegate(d)
            if (getMainLocation() == null) setMainLocation(
                MFBLocation(
                    c!!,
                    fl
                )
            ) else getMainLocation()!!
                .setListener(fl)
            if (d != null && pendingAction != null) {
                performActionForListener(pendingAction)
                pendingAction = null
            }
        }

        fun registerNotifyDataChange(o: Invalidatable) {
            rgNotifyDataChanged.add(o)
        }

        fun registerNotifyResetAll(o: Invalidatable) {
            rgNotifyResetAll.add(o)
        }

        fun unregisterNotify(o: Invalidatable) {
            rgNotifyDataChanged.remove(o)
            rgNotifyResetAll.remove(o)
        }

        fun invalidateAll() {
            for (o in rgNotifyResetAll) o.invalidate()
        }

        fun invalidateCachedTotals() {
            for (o in rgNotifyDataChanged) o.invalidate()
        }
    }
}