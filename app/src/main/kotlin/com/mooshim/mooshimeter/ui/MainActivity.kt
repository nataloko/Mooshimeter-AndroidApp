package com.mooshim.mooshimeter.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.mooshim.mooshimeter.MooshimeterApplication
import com.mooshim.mooshimeter.device.MeterRepository
import com.mooshim.mooshimeter.ui.console.ConsoleScreen
import com.mooshim.mooshimeter.ui.console.ConsoleViewModel
import com.mooshim.mooshimeter.ui.graph.GraphScreen
import com.mooshim.mooshimeter.ui.graph.GraphViewModel
import com.mooshim.mooshimeter.ui.logs.LogsScreen
import com.mooshim.mooshimeter.ui.logs.LogsViewModel
import com.mooshim.mooshimeter.ui.meter.MeterScreen
import com.mooshim.mooshimeter.ui.meter.MeterViewModel
import com.mooshim.mooshimeter.ui.scan.ScanScreen
import com.mooshim.mooshimeter.ui.scan.ScanViewModel
import com.mooshim.mooshimeter.ui.settings.SettingsScreen
import androidx.compose.ui.platform.LocalContext
import com.mooshim.mooshimeter.ui.theme.MooshimeterTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val repository = (application as MooshimeterApplication).repository

        setContent {
            MooshimeterTheme {
                MooshimeterNavHost(repository)
            }
        }
    }
}

private object Routes {
    const val SCAN = "scan"
    const val METER = "meter/{address}"
    const val GRAPH = "graph/{address}"
    const val CONSOLE = "console/{address}"
    const val LOGS = "logs/{address}"
    const val SETTINGS = "settings"

    fun meter(address: String) = "meter/$address"
    fun graph(address: String) = "graph/$address"
    fun console(address: String) = "console/$address"
    fun logs(address: String) = "logs/$address"
}

@Composable
private fun MooshimeterNavHost(repository: MeterRepository) {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = Routes.SCAN) {
        composable(Routes.SCAN) {
            val application = androidx.compose.ui.platform.LocalContext.current
                .applicationContext as MooshimeterApplication
            val viewModel: ScanViewModel = viewModel(
                factory = factoryFor { ScanViewModel(application, repository) },
            )
            ScanScreen(
                viewModel = viewModel,
                onMeterOpened = { address -> navController.navigate(Routes.meter(address)) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                modifier = Modifier,
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                preferences = (LocalContext.current.applicationContext as MooshimeterApplication)
                    .globalPreferences,
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            Routes.METER,
            arguments = listOf(navArgument("address") { type = NavType.StringType }),
        ) { entry ->
            // The session is resolved from the repository by address, so this survives
            // rotation and back-stack changes without any special handling.
            val address = entry.arguments?.getString("address").orEmpty()
            val viewModel: MeterViewModel = viewModel(
                key = address,
                factory = factoryFor { MeterViewModel(address, repository) },
            )
            MeterScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onOpenGraph = { navController.navigate(Routes.graph(address)) },
                onOpenConsole = { navController.navigate(Routes.console(address)) },
                onOpenLogs = { navController.navigate(Routes.logs(address)) },
            )
        }

        composable(
            Routes.LOGS,
            arguments = listOf(navArgument("address") { type = NavType.StringType }),
        ) { entry ->
            val address = entry.arguments?.getString("address").orEmpty()
            val viewModel: LogsViewModel = viewModel(
                key = "logs-$address",
                factory = factoryFor { LogsViewModel(address, repository) },
            )
            LogsScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            Routes.CONSOLE,
            arguments = listOf(navArgument("address") { type = NavType.StringType }),
        ) { entry ->
            val address = entry.arguments?.getString("address").orEmpty()
            val viewModel: ConsoleViewModel = viewModel(
                key = "console-$address",
                factory = factoryFor { ConsoleViewModel(address, repository) },
            )
            ConsoleScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            Routes.GRAPH,
            arguments = listOf(navArgument("address") { type = NavType.StringType }),
        ) { entry ->
            val address = entry.arguments?.getString("address").orEmpty()
            val viewModel: GraphViewModel = viewModel(
                key = "graph-$address",
                factory = factoryFor { GraphViewModel(address, repository) },
            )
            GraphScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
            )
        }
    }
}

/** Minimal ViewModel factory; the app has too few dependencies to warrant a DI framework. */
private inline fun <reified T : ViewModel> factoryFor(
    crossinline create: () -> T,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = create() as VM
}
