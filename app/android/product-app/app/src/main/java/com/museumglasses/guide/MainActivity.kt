package com.museumglasses.guide

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.museumglasses.guide.ui.screens.BrowseScreen
import com.museumglasses.guide.ui.screens.CaptureScreen
import com.museumglasses.guide.ui.screens.ExhibitScreen
import com.museumglasses.guide.ui.screens.HistoryScreen
import com.museumglasses.guide.ui.screens.HomeScreen
import com.museumglasses.guide.ui.screens.OnboardingScreen
import com.museumglasses.guide.ui.screens.PairingScreen
import com.museumglasses.guide.ui.screens.SettingsScreen
import com.museumglasses.guide.ui.theme.GuideTheme
import com.museumglasses.guide.ui.theme.Palette

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Palette.WarmWhite.toArgb(), Palette.Ink.toArgb()),
            navigationBarStyle = SystemBarStyle.light(Palette.WarmWhite.toArgb(), Palette.Ink.toArgb()),
        )
        super.onCreate(savedInstanceState)
        setContent {
            GuideTheme {
                Box(Modifier.fillMaxSize().background(Palette.WarmWhite)) { GuideNavHost() }
            }
        }
    }
}

object Routes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val PAIRING = "pairing"
    const val CAPTURE = "capture?source={source}&uri={uri}"
    const val EXHIBIT = "exhibit/{id}"
    const val BROWSE = "browse?pick={pick}"
    const val HISTORY = "history"
    const val SETTINGS = "settings"

    fun captureFromGlasses() = "capture?source=glasses&uri="
    fun captureFromGallery(uri: Uri) = "capture?source=gallery&uri=" + Uri.encode(uri.toString())
    fun exhibit(id: String) = "exhibit/$id"
    fun browse(pick: Boolean) = "browse?pick=$pick"
}

/** 选择展品页把结果写回上一页的 SavedStateHandle。 */
const val PICKED_ARTIFACT_KEY = "picked_artifact"

@Composable
fun container(): AppContainer = (LocalContext.current.applicationContext as GuideApp).container

@Composable
private fun GuideNavHost() {
    val app = container()
    // 只在启动时读一次决定首页；不要让 NavHost 跟随设置变化重组，否则会重建导航图、丢失返回栈
    var start by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        start = if (app.settings.current().onboardingDone) Routes.HOME else Routes.ONBOARDING
    }
    val startDestination = start ?: return
    val nav = rememberNavController()

    NavHost(navController = nav, startDestination = startDestination) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(onDone = {
                nav.navigate(Routes.HOME) { popUpTo(Routes.ONBOARDING) { inclusive = true } }
            })
        }
        composable(Routes.HOME) { HomeScreen(nav) }
        composable(Routes.PAIRING) { PairingScreen(onBack = { nav.popBackStack() }) }
        composable(
            Routes.CAPTURE,
            arguments = listOf(
                navArgument("source") { type = NavType.StringType; defaultValue = "glasses" },
                navArgument("uri") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            CaptureScreen(
                nav = nav,
                entry = entry,
                fromGallery = entry.arguments?.getString("source") == "gallery",
                galleryUri = entry.arguments?.getString("uri")?.takeIf { it.isNotEmpty() }?.let(Uri::parse),
            )
        }
        composable(Routes.EXHIBIT, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            ExhibitScreen(id = entry.arguments?.getString("id").orEmpty(), onBack = { nav.popBackStack() })
        }
        composable(Routes.BROWSE, arguments = listOf(navArgument("pick") { type = NavType.BoolType; defaultValue = false })) { entry ->
            BrowseScreen(nav = nav, pickMode = entry.arguments?.getBoolean("pick") == true)
        }
        composable(Routes.HISTORY) { HistoryScreen(nav) }
        composable(Routes.SETTINGS) { SettingsScreen(onBack = { nav.popBackStack() }) }
    }
}
