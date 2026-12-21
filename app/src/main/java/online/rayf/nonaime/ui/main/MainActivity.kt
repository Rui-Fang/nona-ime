/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.navOptions
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupWithNavController
import online.rayf.nonaime.R
import online.rayf.nonaime.data.prefs.NonaPrefs
import online.rayf.nonaime.databinding.ActivityMainBinding
import online.rayf.nonaime.engine.NonaEngineManager
import online.rayf.nonaime.ui.main.settings.SettingsRoute
import online.rayf.nonaime.ui.setup.SetupActivity
import online.rayf.nonaime.utils.navigateWithAnim
import online.rayf.nonaime.utils.parcelable
import online.rayf.nonaime.utils.startActivity

class MainActivity : AppCompatActivity() {

    private val viewModel: MainViewModel by viewModels()
    private lateinit var navController: NavController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NonaEngineManager.ensureInitialized(applicationContext)

        val binding = ActivityMainBinding.inflate(layoutInflater)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = navBars.left
                rightMargin = navBars.right
            }
            binding.appBar.updatePadding(top = statusBars.top)
            windowInsets
        }
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        val appBarConfiguration = AppBarConfiguration(topLevelDestinationIds = setOf())
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        navController = navHostFragment.navController
        navController.graph = SettingsRoute.createGraph(navController)
        binding.toolbar.setupWithNavController(navController, appBarConfiguration)
        binding.toolbar.setNavigationOnClickListener {
            if (!navController.navigateUp()) {
                onBackPressedDispatcher.onBackPressed()
            }
        }
        navController.addOnDestinationChangedListener { _, dest, _ ->
            dest.label?.let { viewModel.setToolbarTitle(it.toString()) }
            binding.toolbar.subtitle = null
        }
        viewModel.toolbarTitle.observe(this) {
            binding.toolbar.title = it
        }
        viewModel.toolbarShadow.observe(this) {
            binding.appBar.isLiftOnScroll = it
            if (!it) binding.appBar.setLifted(false)
        }

        if (savedInstanceState == null) {
            if (intent?.action == Intent.ACTION_MAIN && SetupActivity.shouldShowUp()) {
                startActivity<SetupActivity>()
            } else {
                processIntent(intent)
            }
        }
        checkNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processIntent(intent)
    }

    private fun navigateRootRoute(route: SettingsRoute) {
        navController.navigate(
            route,
            navOptions {
                launchSingleTop = true
                popUpTo(SettingsRoute.Index) { inclusive = false }
            }
        )
    }

    private fun processIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_VIEW) {
            intent.data?.let { handleImportUri(it) }
            return
        }
        val stringRoute = intent.getStringExtra(EXTRA_SETTINGS_ROUTE)
        if (stringRoute != null) {
            val dest: SettingsRoute? = when (stringRoute) {
                "theme" -> SettingsRoute.Theme
                "keyboard" -> SettingsRoute.VirtualKeyboard
                "toolbar" -> SettingsRoute.Toolbar
                "external_dicts" -> SettingsRoute.PinyinDict()
                "user_dict" -> SettingsRoute.UserDictionary()
                "engine" -> SettingsRoute.EngineSettings
                else -> null
            }
            dest?.let { navigateRootRoute(it) }
            return
        }
        intent.parcelable<SettingsRoute>(EXTRA_SETTINGS_ROUTE)?.let {
            navigateRootRoute(it)
        }
    }

    private fun handleImportUri(uri: Uri) {
        navigateRootRoute(SettingsRoute.PinyinDict(uri))
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                return
            }
            val needNotifications = NonaPrefs.getInstance().internal.needNotifications
            if (needNotifications.getValue()) {
                needNotifications.setValue(false)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
            }
        }
    }

    companion object {
        const val EXTRA_SETTINGS_ROUTE = "settings_route"
    }
}
