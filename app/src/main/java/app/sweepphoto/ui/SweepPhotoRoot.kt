package app.sweepphoto.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import app.sweepphoto.R
import app.sweepphoto.SweepPhotoApplication
import app.sweepphoto.diagnostics.DiagnosticsConsent
import app.sweepphoto.media.MediaPermissionState
import app.sweepphoto.media.MediaPermissions
import app.sweepphoto.ui.home.HomeScreen
import app.sweepphoto.ui.home.ShowcaseViewerScreen
import app.sweepphoto.ui.onboarding.OnboardingScreen
import app.sweepphoto.ui.pending.PendingDeletionScreen
import app.sweepphoto.ui.permission.PermissionScreen
import app.sweepphoto.ui.settings.PrivacyPolicyScreen
import app.sweepphoto.ui.settings.AboutScreen
import app.sweepphoto.ui.settings.SettingsScreen
import app.sweepphoto.ui.theme.ProvideSystemBarsState
import app.sweepphoto.ui.theme.SweepTheme
import app.sweepphoto.ui.theme.SystemBarsEffect
import app.sweepphoto.ui.theme.SystemBarsState
import app.sweepphoto.ui.workspace.WorkspaceScreen
import app.sweepphoto.ui.workspace.WorkspaceViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val ROUTE_HOME = "home"
private const val ROUTE_WORKSPACE = "workspace"
private const val ROUTE_PENDING = "pending"
private const val ROUTE_SHOWCASE = "showcase"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_ABOUT = "about"

@Composable
fun SweepPhotoRoot(viewModel: MainViewModel = viewModel()) {
    val systemBars = remember { SystemBarsState() }
    val themeDark = SweepTheme.colors.isDark
    ProvideSystemBarsState(systemBars) {
        RootContent(viewModel)
        SystemBarsEffect(systemBars, themeDark = themeDark)
    }
}

@Composable
private fun RootContent(viewModel: MainViewModel) {
    val context = LocalContext.current
    val permission by viewModel.permissionState.collectAsStateWithLifecycle()

    // Permission is re-read from the system on every resume, not cached as a boolean.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var requestAttempted by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        requestAttempted = true
        viewModel.refreshPermission()
    }
    val requestPermissions: () -> Unit = {
        permissionLauncher.launch(MediaPermissions.requiredPermissions())
    }

    val app = context.applicationContext as SweepPhotoApplication
    val diagnosticsPreferences = app.diagnosticsPreferences
    val themeMode by app.themePreferences.themeMode.collectAsStateWithLifecycle()
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }
    val onboardingSeen by app.onboardingPreferences.seen.collectAsStateWithLifecycle()
    if (!onboardingSeen) {
        OnboardingScreen(onDone = { app.onboardingPreferences.markSeen() })
        return
    }

    var privacyDecided by rememberSaveable {
        mutableStateOf(diagnosticsPreferences.policy().consent != DiagnosticsConsent.UNDECIDED)
    }

    if (!privacyDecided) {
        PrivacyPolicyScreen(
            onAccept = {
                diagnosticsPreferences.setConsent(DiagnosticsConsent.UPLOAD_ALLOWED)
                diagnosticsPreferences.setUploadEnabled(true)
                app.crashReporter.startIfAllowed(diagnosticsPreferences.policy())
                privacyDecided = true
            },
            onLocalOnly = {
                diagnosticsPreferences.setConsent(DiagnosticsConsent.LOCAL_ONLY)
                diagnosticsPreferences.setUploadEnabled(false)
                privacyDecided = true
            }
        )
        return
    }

    if (permission == MediaPermissionState.NONE) {
        PermissionScreen(
            requestAttempted = requestAttempted,
            onRequest = requestPermissions,
            onOpenSettings = { context.openAppSettings() }
        )
    } else {
        val navController = rememberNavController()
        NavHost(
            navController = navController,
            startDestination = ROUTE_HOME,
            enterTransition = {
                if (reduceMotion) {
                    EnterTransition.None
                } else {
                    fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                        slideInHorizontally(tween(220, easing = FastOutSlowInEasing)) { it / 14 }
                }
            },
            exitTransition = {
                if (reduceMotion) {
                    ExitTransition.None
                } else {
                    fadeOut(tween(150, easing = FastOutSlowInEasing))
                }
            },
            popEnterTransition = {
                if (reduceMotion) {
                    EnterTransition.None
                } else {
                    fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                        slideInHorizontally(tween(220, easing = FastOutSlowInEasing)) { -it / 14 }
                }
            },
            popExitTransition = {
                if (reduceMotion) {
                    ExitTransition.None
                } else {
                    fadeOut(tween(150, easing = FastOutSlowInEasing)) +
                        slideOutHorizontally(tween(200, easing = FastOutSlowInEasing)) { it / 14 }
                }
            }
        ) {
            composable(ROUTE_HOME) {
                HomeScreen(
                    viewModel = viewModel,
                    partialAccess = permission == MediaPermissionState.PARTIAL,
                    onRequestMoreAccess = requestPermissions,
                    onStartOrganizing = { navController.navigate(ROUTE_WORKSPACE) },
                    onOpenPending = { navController.navigate(ROUTE_PENDING) },
                    onOpenSettings = { navController.navigate(ROUTE_SETTINGS) },
                    onOpenAbout = { navController.navigate(ROUTE_ABOUT) },
                    onOpenShowcase = { photos ->
                        viewModel.openShowcase(photos)
                        navController.navigate(ROUTE_SHOWCASE)
                    }
                )
            }
            composable(ROUTE_WORKSPACE) {
                WorkspaceScreen(
                    viewModel = viewModel<WorkspaceViewModel>(),
                    onBack = { navController.popBackStack() },
                    onOpenPending = {
                        navController.navigate(ROUTE_PENDING) { launchSingleTop = true }
                    }
                )
            }
            composable(ROUTE_PENDING) {
                PendingDeletionScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(ROUTE_SETTINGS) {
                val prefs = app.diagnosticsPreferences
                val exportScope = rememberCoroutineScope()
                var exporting by remember { mutableStateOf(false) }
                var crashUploadEnabled by remember {
                    mutableStateOf(prefs.policy().canStartCrashReporting)
                }
                SettingsScreen(
                    photoAccessLabel = stringResource(
                        if (permission == MediaPermissionState.PARTIAL) {
                            R.string.settings_access_partial
                        } else {
                            R.string.settings_access_full
                        }
                    ),
                    crashUploadEnabled = crashUploadEnabled,
                    onToggleCrashUpload = { enabled ->
                        if (enabled) {
                            prefs.setConsent(DiagnosticsConsent.UPLOAD_ALLOWED)
                            prefs.setUploadEnabled(true)
                            app.crashReporter.startIfAllowed(prefs.policy())
                        } else {
                            prefs.setUploadEnabled(false)
                        }
                        crashUploadEnabled = enabled
                    },
                    onOpenSystemSettings = { context.openAppSettings() },
                    onExportDiagnostics = {
                        if (!exporting) {
                            exporting = true
                            exportScope.launch {
                                try {
                                    exportDiagnostics(context, app)
                                } finally {
                                    exporting = false
                                }
                            }
                        }
                    },
                    onBack = { navController.popBackStack() },
                    themeMode = themeMode,
                    onSelectThemeMode = { mode -> app.themePreferences.setThemeMode(mode) }
                )
            }
            composable(ROUTE_ABOUT) {
                AboutScreen(onBack = { navController.popBackStack() })
            }
            composable(ROUTE_SHOWCASE) {
                val showcasePhotos by viewModel.showcasePhotos.collectAsStateWithLifecycle()
                ShowcaseViewerScreen(
                    photos = showcasePhotos,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}

private suspend fun exportDiagnostics(context: Context, app: SweepPhotoApplication) {
    try {
        val uri = app.diagnosticsExporter.export()
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(send, context.getString(R.string.settings_export_chooser))
        )
        app.operationLog.record("diagnostics:export result=ok")
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        app.operationLog.failure("diagnostics:export result=failed", error)
        Toast.makeText(
            context,
            context.getString(R.string.settings_export_failed),
            Toast.LENGTH_SHORT
        ).show()
    }
}

private fun Context.openAppSettings() {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null)
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    startActivity(intent)
}
