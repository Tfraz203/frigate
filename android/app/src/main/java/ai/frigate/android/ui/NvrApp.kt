package ai.frigate.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("sites", "Sites", Icons.Default.Place),
    Tab("alerts", "Alerts", Icons.Default.Notifications),
    Tab("live", "Live", Icons.Default.Videocam),
    Tab("recap", "Recap", Icons.Default.ViewList),
    Tab("cameras", "Cameras", Icons.Default.Settings),
)

@Composable
fun NvrApp(model: FleetViewModel) {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val current = backStack?.destination?.route
    FrigateTheme {
        Scaffold(
            containerColor = Color(0xFF0F1420),
            bottomBar = {
                NavigationBar(containerColor = Color(0xFF171E2E)) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = current == tab.route,
                            onClick = {
                                nav.navigate(tab.route) {
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            },
        ) { padding ->
            NavHost(
                navController = nav,
                startDestination = "sites",
                modifier = Modifier.padding(padding),
            ) {
                composable("sites") {
                    SitesScreen(model, onOpen = { id -> nav.navigate("site/$id") }, onAdd = { nav.navigate("add") })
                }
                composable("site/{siteId}") { entry ->
                    SiteDetailScreen(model, entry.arguments?.getString("siteId").orEmpty())
                }
                composable("alerts") { AlertsScreen(model) }
                composable("live") { LiveScreen(model) { nav.navigate("phone") } }
                composable("recap") { RecapScreen(model) }
                composable("cameras") {
                    CamerasScreen(model, onWizard = {
                        model.startWizard()
                        nav.navigate("wizard")
                    }, onRules = { nav.navigate("rules") }, onSettings = { nav.navigate("settings") })
                }
                composable("wizard") { WizardScreen(model) }
                composable("rules") { RulesScreen(model) }
                composable("settings") { SettingsScreen(model) }
                composable("phone") { PhoneCameraScreen() }
                composable("add") { AddNodeScreen(model) }
            }
        }
    }
}
