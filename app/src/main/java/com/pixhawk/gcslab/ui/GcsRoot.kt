package com.pixhawk.gcslab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pixhawk.gcslab.ui.companion.CompanionScreen
import com.pixhawk.gcslab.ui.components.HSpace
import com.pixhawk.gcslab.ui.components.RoundIconButton
import com.pixhawk.gcslab.ui.components.Toaster
import com.pixhawk.gcslab.ui.connect.ConnectScreen
import com.pixhawk.gcslab.ui.fly.FlyScreen
import com.pixhawk.gcslab.ui.home.HomeScreen
import com.pixhawk.gcslab.ui.params.ParamsScreen
import com.pixhawk.gcslab.ui.plan.PlanScreen
import com.pixhawk.gcslab.ui.settings.SettingsScreen
import com.pixhawk.gcslab.ui.setup.SetupScreen
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.ui.theme.GcsType
import com.pixhawk.gcslab.ui.tools.ToolsScreen

enum class Dest(val title: String) {
    HOME("Home"), FLY("Fly"), LINK("Connection"), PLAN("Mission planning"), SETUP("Setup & calibration"),
    PARAMS("Parameters"), TOOLS("Logs & tools"), COMPANION("Companion camera"), SETTINGS("Settings"),
}

/** Safe area for content: system bars (when shown) plus the camera cutout. */
val SafeInsets: WindowInsets @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

@Composable
fun GcsRoot() {
    var dest by rememberSaveable { mutableStateOf(Dest.HOME) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { Toaster.messages.collect { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(it) } }
    BackHandler(enabled = dest != Dest.HOME) { dest = Dest.HOME }

    Box(Modifier.fillMaxSize().background(GcsColors.Background)) {
        AnimatedContent(dest, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "dest") { d ->
            when (d) {
                Dest.HOME -> HomeScreen(onNavigate = { dest = it })
                Dest.FLY -> FlyScreen(onBack = { dest = Dest.HOME }, onOpen = { dest = it })
                else -> PageScaffold(d.title, onBack = { dest = Dest.HOME }) {
                    when (d) {
                        Dest.LINK -> ConnectScreen()
                        Dest.PLAN -> PlanScreen()
                        Dest.SETUP -> SetupScreen()
                        Dest.PARAMS -> ParamsScreen()
                        Dest.TOOLS -> ToolsScreen()
                        Dest.COMPANION -> CompanionScreen()
                        Dest.SETTINGS -> SettingsScreen()
                        else -> Unit
                    }
                }
            }
        }
        SnackbarHost(
            snackbar,
            Modifier.align(Alignment.TopCenter).windowInsetsPadding(SafeInsets).padding(top = 52.dp),
        ) { data ->
            Snackbar(
                data, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                containerColor = GcsColors.GlassStrong, contentColor = GcsColors.Text,
            )
        }
    }
}

/** Standard page: back button + title bar on black, content below. */
@Composable
fun PageScaffold(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(GcsColors.Background).windowInsetsPadding(SafeInsets)) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIconButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", size = 36.dp, onClick = onBack)
            HSpace(12)
            Text(title, style = GcsType.Title, modifier = Modifier.weight(1f))
            actions()
        }
        Box(Modifier.fillMaxSize()) { content() }
    }
}
