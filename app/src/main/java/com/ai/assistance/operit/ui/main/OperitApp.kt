package com.ai.assistance.operit.ui.main

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import androidx.navigation.compose.rememberNavController
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.core.config.DistributionConfig
import com.ai.assistance.operit.data.security.PluginDenylistRepository
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.ui.common.NavItem
import com.ai.assistance.operit.ui.main.components.AppContent
import com.ai.assistance.operit.ui.main.layout.PhoneLayout
import com.ai.assistance.operit.ui.main.layout.TabletLayout
import com.ai.assistance.operit.ui.main.navigation.AppNavigationModel
import com.ai.assistance.operit.ui.main.navigation.AppRouteCatalog
import com.ai.assistance.operit.ui.main.screens.Screen
import com.ai.assistance.operit.ui.main.navigation.AppRouterGateway
import com.ai.assistance.operit.ui.main.navigation.AppNavigationViewModel
import com.ai.assistance.operit.ui.main.navigation.AppRouteDiscoveryGateway
import com.ai.assistance.operit.ui.main.navigation.screenKeysAliveOnStack
import com.ai.assistance.operit.ui.main.navigation.NavigationEntrySpec
import com.ai.assistance.operit.ui.main.navigation.NavigationSurface
import com.ai.assistance.operit.ui.main.navigation.RouteEntrySource
import com.ai.assistance.operit.ui.main.navigation.LocalRouteBackGuardRegistry
import com.ai.assistance.operit.ui.main.navigation.RouteBackGuardRegistry
import com.ai.assistance.operit.ui.main.navigation.RouteEntry
import com.ai.assistance.operit.util.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.update.screens.UpdateScreen
import com.ai.assistance.operit.ui.permissions.PermissionCircuitBreakerDialogHost
import com.ai.assistance.operit.util.AppLogger

// 为TopAppBar的actions提供CompositionLocal
// 它允许子组件（如AIChatScreen）向上提供它们的action Composable
val LocalTopBarActions = compositionLocalOf<(@Composable (RowScope.() -> Unit)) -> Unit> { {} }

/** Opens the side drawer (phone) or toggles the sidebar (tablet), for pages without a top bar. */
val LocalOpenAppDrawer = compositionLocalOf<() -> Unit> { {} }

/**
 * Told true when Orbit's list of Orbits (none running) comes on screen and false when it goes.
 * Inside Orbit it is the only page whose menu opens the app's sidebar on a tablet.
 */
val LocalOrbitHomeShown = compositionLocalOf<(Boolean) -> Unit> { {} }

class TopBarTitleContent(val content: @Composable () -> Unit)

val LocalTopBarTitleContent = compositionLocalOf<(TopBarTitleContent?) -> Unit> { {} }
val LocalAppNavigationModel = compositionLocalOf<AppNavigationModel?> { null }
internal val LocalActiveRouteId = compositionLocalOf<(() -> String)?> { null }

enum class NavigationTransitionSource {
    DEFAULT,
    DRAWER
}

private const val TAG = "OperitApp"

/** The old normal chat page's route, still carried by widgets made before it was removed. */
private const val LEGACY_CHAT_ROUTE_ID = "native.ai_chat"

/** Orbit is the app's home: back at its root leaves the app; any other page goes back toward it. */
internal fun shouldHandleSystemBack(canPop: Boolean, currentScreen: Screen): Boolean =
    currentScreen !is Screen.Orbit

private data class NetworkStateSnapshot(
    val isAvailable: Boolean,
    val type: String
)

/**
 * What the one shared [AppContent] shows. Made again on every composition and passed in, so the
 * content moved between the phone and tablet layouts never keeps a value from an earlier frame.
 */
private class AppContentInputs(
    val currentRouteEntry: RouteEntry,
    val currentScreen: Screen,
    val selectedItem: NavItem?,
    val useTabletLayout: Boolean,
    val isTabletSidebarExpanded: Boolean,
    val isLoading: Boolean,
    val navController: NavController,
    val scope: CoroutineScope,
    val drawerState: DrawerState,
    val showFpsCounter: Boolean,
    val enableNavigationAnimation: Boolean,
    val navigationTransitionSource: NavigationTransitionSource,
    val onScreenChange: (Screen) -> Unit,
    val onToggleSidebar: () -> Unit,
    val navigateToTokenConfig: () -> Unit,
    val canGoBack: Boolean,
    val onGoBack: () -> Unit,
    val isNavigatingBack: Boolean,
    val actions: @Composable RowScope.() -> Unit,
    val titleContent: TopBarTitleContent?,
    val aliveScreenKeys: Set<String>,
)

@Composable
fun OperitApp(
    initialNavItem: NavItem = NavItem.Orbit,
    toolHandler: AIToolHandler? = null,
    shortcutNavRequest: NavItem? = null,
    shortcutNavRequestId: Long = 0L,
    routeNavRequest: String? = null,
    routeNavArgs: Map<String, Any?> = emptyMap(),
    routeNavRequestId: Long = 0L,
    onShortcutNavHandled: (Long) -> Unit = {},
    onCurrentNavItemChanged: (NavItem) -> Unit = {},
    onRouteNavHandled: (Long) -> Unit = {}
) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val packageManager = remember {
        PackageManager.getInstance(context, AIToolHandler.getInstance(context))
    }
    val pluginDenylistRepository = remember {
        PluginDenylistRepository(appContext, DistributionConfig.PLUGIN_DENYLIST_POINTER_URL)
    }
    var navigationRevision by remember { mutableStateOf(0) }
    val configuration = LocalConfiguration.current
    val navigationModel = remember(context, configuration, navigationRevision) { AppRouteCatalog.build(context) }

    val navigationViewModel: AppNavigationViewModel = viewModel()
    val routerState = navigationViewModel.getOrCreateRouter {
        // Resolve a targeted launch before rendering its first frame.
        val restoredEntry = navigationViewModel.restoredEntry
        if (routeNavRequest != null && navigationModel.routesById.containsKey(routeNavRequest)) {
            com.ai.assistance.operit.ui.main.navigation.RouteEntry(
                routeId = routeNavRequest,
                args = routeNavArgs,
            )
        } else if (shortcutNavRequest != null) {
            AppRouteCatalog.initialEntry(shortcutNavRequest)
        } else if (restoredEntry != null && AppRouteCatalog.resolveScreen(navigationModel, restoredEntry) != null) {
            restoredEntry
        } else {
            AppRouteCatalog.initialEntry(initialNavItem)
        }
    }
    val routeBackGuardRegistry = remember { RouteBackGuardRegistry() }
    val currentRouteEntry = routerState.currentEntry
    val currentScreen = AppRouteCatalog.resolveScreen(navigationModel, currentRouteEntry) ?: Screen.Orbit
    // Orbit says itself when its chat has drawn. Any other first page (a shortcut's, a widget's
    // route) opens the launch mark once it has drawn.
    val firstPageIsOrbit = remember { currentScreen is Screen.Orbit }
    if (!firstPageIsOrbit) MarkLaunchReadyAfterFrame()
    val selectedItem = currentScreen.navItem
    // 当前导航栈中仍存活的路由 screenKey（路由级 ViewModelStore 清理依据：
    // AppContent 在转场完成时只保留这些键的 owner）
    val aliveScreenKeys: Set<String> =
        screenKeysAliveOnStack(routerState.backStack) { entry ->
            AppRouteCatalog.resolveScreen(navigationModel, entry)
        }
    val pluginSidebarEntries =
        remember(navigationModel) {
            navigationModel.navigationEntries.filter {
                it.surface == NavigationSurface.MAIN_SIDEBAR_PLUGINS
            }
        }

    // 跟踪是否是返回操作
    var isNavigatingBack by remember { mutableStateOf(false) }
    var navigationTransitionSource by remember {
        mutableStateOf(NavigationTransitionSource.DEFAULT)
    }

    // 用于存储由子屏幕提供的TopAppBar Actions
    var topBarActions by remember { mutableStateOf<@Composable RowScope.() -> Unit>({}) }
    var topBarTitleContent by remember { mutableStateOf<TopBarTitleContent?>(null) }
    var lastHandledShortcutRequestId by remember { mutableStateOf(0L) }
    var lastHandledRouteRequestId by remember { mutableStateOf(0L) }

    LaunchedEffect(selectedItem) {
        selectedItem?.let { navItem ->
            onCurrentNavItemChanged(navItem)
        }
    }

    LaunchedEffect(shortcutNavRequestId, shortcutNavRequest) {
        val requestNavItem = shortcutNavRequest
        if (requestNavItem == null || shortcutNavRequestId == 0L) {
            return@LaunchedEffect
        }
        if (shortcutNavRequestId == lastHandledShortcutRequestId) {
            return@LaunchedEffect
        }

        val targetEntry = AppRouteCatalog.initialEntry(requestNavItem)
        isNavigatingBack = false
        navigationTransitionSource = NavigationTransitionSource.DEFAULT
        // Already showing that page: keep it as it is. A new entry would rebuild the page and lose
        // what it shows (an Orbit's side chat goes back to its main chat, with a reload).
        if (!(routerState.backStack.size == 1 && currentRouteEntry.routeId == targetEntry.routeId &&
                currentRouteEntry.args == targetEntry.args)) {
            routerState.resetTo(targetEntry)
        }
        lastHandledShortcutRequestId = shortcutNavRequestId
        onShortcutNavHandled(shortcutNavRequestId)
    }

    LaunchedEffect(routeNavRequestId, routeNavRequest, routeNavArgs, navigationModel) {
        val requestRouteId = routeNavRequest?.trim().orEmpty()
        if (requestRouteId.isBlank() || routeNavRequestId == 0L) {
            return@LaunchedEffect
        }
        if (routeNavRequestId == lastHandledRouteRequestId) {
            return@LaunchedEffect
        }
        if (navigationModel.routesById[requestRouteId] == null) {
            if (requestRouteId == LEGACY_CHAT_ROUTE_ID) {
                // A widget made for the old chat page opens Orbit, the app's home now. Already on
                // Orbit's root, it stays as it is (a new entry would reload the page).
                val orbitEntry = AppRouteCatalog.initialEntry(NavItem.Orbit)
                isNavigatingBack = false
                navigationTransitionSource = NavigationTransitionSource.DEFAULT
                if (!(routerState.backStack.size == 1 && currentRouteEntry.routeId == orbitEntry.routeId)) {
                    routerState.resetTo(orbitEntry)
                }
            } else {
                AppLogger.w(TAG, "Ignored pending route navigation for unknown routeId=$requestRouteId")
            }
            lastHandledRouteRequestId = routeNavRequestId
            onRouteNavHandled(routeNavRequestId)
            return@LaunchedEffect
        }
        isNavigatingBack = false
        navigationTransitionSource = NavigationTransitionSource.DEFAULT
        routerState.resetTo(
            com.ai.assistance.operit.ui.main.navigation.RouteEntry(
                routeId = requestRouteId,
                args = routeNavArgs,
                source = RouteEntrySource.DEFAULT
            )
        )
        lastHandledRouteRequestId = routeNavRequestId
        onRouteNavHandled(routeNavRequestId)
    }

    // 当currentScreen改变时，检查是否需要清空TopBarActions
    // 这是为了解决从有action的屏幕导航到无action的屏幕时，action残留的问题
    LaunchedEffect(currentScreen) {
        // The Orbit page hosts the chat screen too, which sets its own actions.
        if (
            currentScreen !is Screen.Orbit &&
                currentScreen !is Screen.TokenConfig
        ) {
            topBarActions = {}
        }
        topBarTitleContent = null
    }

    // Navigation functions
    fun navigateTo(newScreen: Screen, fromDrawer: Boolean = false) {
        isNavigatingBack = false
        navigationTransitionSource =
            if (fromDrawer) NavigationTransitionSource.DRAWER
            else NavigationTransitionSource.DEFAULT
        val nextEntry =
            AppRouteCatalog.toEntry(
                screen = newScreen,
                source =
                    if (fromDrawer) RouteEntrySource.DRAWER
                    else RouteEntrySource.DEFAULT
            )
        if (currentRouteEntry.routeId == nextEntry.routeId && currentRouteEntry.args == nextEntry.args) {
            return
        }
        if (fromDrawer) {
            routerState.resetTo(nextEntry)
        } else {
            routerState.navigate(
                routeId = nextEntry.routeId,
                args = nextEntry.args,
                source = nextEntry.source,
                routeSpec = navigationModel.routesById[nextEntry.routeId]
            )
        }
    }

    fun performGoBack() {
        if (routerState.canPop) {
            isNavigatingBack = true
            navigationTransitionSource = NavigationTransitionSource.DEFAULT
            routerState.pop()
        } else if (currentScreen !is Screen.Orbit) {
            isNavigatingBack = true
            navigationTransitionSource = NavigationTransitionSource.DEFAULT
            routerState.resetTo(AppRouteCatalog.toEntry(Screen.Orbit))
        }
    }

    var isBackRequestInProgress by remember { mutableStateOf(false) }

    fun requestGoBack() {
        val requestedRouteInstanceId = routerState.currentEntry.instanceId
        if (!routeBackGuardRegistry.hasGuard(requestedRouteInstanceId)) {
            performGoBack()
            return
        }
        if (isBackRequestInProgress) {
            return
        }

        isBackRequestInProgress = true
        scope.launch {
            try {
                val canNavigateBack =
                    routeBackGuardRegistry.canNavigateBack(requestedRouteInstanceId)
                if (
                    canNavigateBack &&
                        routerState.currentEntry.instanceId == requestedRouteInstanceId
                ) {
                    performGoBack()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "返回处理失败", e)
            } finally {
                isBackRequestInProgress = false
            }
        }
    }

    fun navigateToNavigationEntry(entry: NavigationEntrySpec) {
        val action = entry.action
        if (action != null) {
            val ownerPackageName = entry.ownerPackageName ?: return
            scope.launch(Dispatchers.IO) {
                packageManager.runToolPkgNavigationEntryAction(
                    containerPackageName = ownerPackageName,
                    entryId = entry.entryId,
                    functionName = action.functionName,
                    inlineFunctionSource = action.functionSource,
                    eventPayload =
                        mapOf(
                            "entryId" to entry.entryId,
                            "routeId" to entry.routeId,
                            "surface" to entry.surface.name.lowercase(),
                            "title" to entry.title,
                            "description" to entry.description
                        )
                ).onFailure { error ->
                    AppLogger.e(
                        TAG,
                        "ToolPkg navigation action failed: entryId=${entry.entryId}, package=$ownerPackageName",
                        error
                    )
                }
            }
            return
        }
        if (currentRouteEntry.routeId == entry.routeId && currentRouteEntry.args == entry.routeArgs) {
            return
        }
        isNavigatingBack = false
        navigationTransitionSource = NavigationTransitionSource.DRAWER
        routerState.resetTo(
            com.ai.assistance.operit.ui.main.navigation.RouteEntry(
                routeId = entry.routeId,
                args = entry.routeArgs,
                source = RouteEntrySource.DRAWER
            )
        )
    }

    // Function to navigate to TokenConfig, treated as sub-navigation.
    fun navigateToTokenConfig() {
        navigateTo(Screen.TokenConfig)
    }

    BackHandler(
        enabled = shouldHandleSystemBack(routerState.canPop, currentScreen),
        onBack = { requestGoBack() },
    )

    val canGoBack = routerState.canPop

    var isLoading by remember { mutableStateOf(false) }

    // Tablet mode sidebar state
    var isTabletSidebarExpanded by remember { mutableStateOf(false) }
    var tabletSidebarWidth by remember { mutableStateOf(280.dp) } // 侧边栏默认宽度
    val collapsedTabletSidebarWidth = 64.dp // 收起时的宽度

    // Device screen size calculation
    val screenWidthDp = configuration.screenWidthDp

    // Determine if using tablet layout based on screen width
    // Using Material Design 3 guidelines:
    // - Less than 600dp: phone
    // - 600dp and above: tablet
    val useTabletLayout = screenWidthDp >= 600

    // Orbit fills the screen: on a tablet the sidebar shrinks to nothing there, so a first-run
    // setup or a chat has no way out to the main app's pages beside it. Only Orbit's list of
    // Orbits keeps its menu, which opens the sidebar until the user leaves that list.
    // A count, since a list sliding out can overlap one sliding in.
    var orbitHomeCount by remember { mutableIntStateOf(0) }
    // Its own flag, so the main app's expanded or collapsed sidebar is as the user left it after Orbit.
    var orbitSidebarOpen by remember { mutableStateOf(false) }
    val reportOrbitHome = remember {
        { shown: Boolean ->
            orbitHomeCount += if (shown) 1 else -1
            // Closed in the same step the list goes, before anything else can be tapped.
            if (orbitHomeCount <= 0) orbitSidebarOpen = false
        }
    }
    val inOrbit = currentScreen is Screen.Orbit
    val orbitHomeShown = orbitHomeCount > 0
    val sidebarExpanded = if (inOrbit) orbitSidebarOpen && orbitHomeShown else isTabletSidebarExpanded
    // Back closes an open menu in Orbit first; there is nothing else on Orbit's list to go back to.
    BackHandler(
        enabled = inOrbit && if (useTabletLayout) sidebarExpanded else drawerState.isOpen,
    ) {
        if (useTabletLayout) orbitSidebarOpen = false else scope.launch { drawerState.close() }
    }

    val navItems = listOf(
        NavItem.AssistantConfig,
        NavItem.Packages,
        NavItem.MemoryBase,
        NavItem.Toolbox,
        NavItem.ShizukuCommands,
        NavItem.Workflow,
        NavItem.Settings,
        NavItem.Help,
        NavItem.About
    )

    // Network state monitoring
    var isNetworkAvailable by remember { mutableStateOf(false) }
    var networkType by remember { mutableStateOf(context.getString(R.string.not_connected)) }

    // Periodically check network status
    LaunchedEffect(Unit) {
        while (true) {
            val snapshot =
                withContext(Dispatchers.IO) {
                    NetworkStateSnapshot(
                        isAvailable = NetworkUtils.isNetworkAvailable(appContext),
                        type = NetworkUtils.getNetworkType(appContext)
                    )
                }
            isNetworkAvailable = snapshot.isAvailable
            networkType = snapshot.type
            delay(10000) // Check every 10 seconds
        }
    }

    LaunchedEffect(isNetworkAvailable) {
        if (!isNetworkAvailable) return@LaunchedEffect

        launch {
            pluginDenylistRepository.refreshFromRemote()
        }
    }

    // Get FPS counter display setting
    val displayPreferencesManager = remember { DisplayPreferencesManager.getInstance(context) }
    val showFpsCounter = displayPreferencesManager.showFpsCounter.collectAsState(initial = false).value
    val enableNavigationAnimation =
        displayPreferencesManager.enableNavigationAnimation
            .collectAsState(initial = true)
            .value

    // Calculate drawer width for phone mode
    val drawerWidth = (screenWidthDp * 0.75).dp // Drawer width is 3/4 of screen width

    // One page tree for both layouts. Moving it between them, rather than building it again, keeps
    // what is on screen (a half-typed key in Orbit's setup, a running step, the open page) when the
    // window crosses 600dp, as split screen and folding phones do.
    val appContent = remember {
        movableContentOf { inputs: AppContentInputs ->
            AppContent(
                currentRouteEntry = inputs.currentRouteEntry,
                currentScreen = inputs.currentScreen,
                selectedItem = inputs.selectedItem,
                useTabletLayout = inputs.useTabletLayout,
                isTabletSidebarExpanded = inputs.isTabletSidebarExpanded,
                isLoading = inputs.isLoading,
                navController = inputs.navController,
                scope = inputs.scope,
                drawerState = inputs.drawerState,
                showFpsCounter = inputs.showFpsCounter,
                enableNavigationAnimation = inputs.enableNavigationAnimation,
                navigationTransitionSource = inputs.navigationTransitionSource,
                onScreenChange = inputs.onScreenChange,
                onToggleSidebar = inputs.onToggleSidebar,
                navigateToTokenConfig = inputs.navigateToTokenConfig,
                canGoBack = inputs.canGoBack,
                onGoBack = inputs.onGoBack,
                isNavigatingBack = inputs.isNavigatingBack,
                actions = inputs.actions,
                titleContent = inputs.titleContent,
                aliveScreenKeys = inputs.aliveScreenKeys,
            )
        }
    }
    val appContentInputs =
        AppContentInputs(
            currentRouteEntry = currentRouteEntry,
            currentScreen = currentScreen,
            selectedItem = selectedItem,
            useTabletLayout = useTabletLayout,
            isTabletSidebarExpanded = useTabletLayout && sidebarExpanded,
            isLoading = isLoading,
            navController = navController,
            scope = scope,
            drawerState = drawerState,
            showFpsCounter = showFpsCounter,
            enableNavigationAnimation = enableNavigationAnimation,
            navigationTransitionSource = navigationTransitionSource,
            onScreenChange = { screen -> navigateTo(screen) },
            // In Orbit only its list may open the sidebar.
            onToggleSidebar = {
                if (!inOrbit) isTabletSidebarExpanded = !isTabletSidebarExpanded
                else if (orbitHomeCount > 0) orbitSidebarOpen = !orbitSidebarOpen
            },
            navigateToTokenConfig = ::navigateToTokenConfig,
            canGoBack = canGoBack,
            onGoBack = ::requestGoBack,
            isNavigatingBack = isNavigatingBack,
            actions = { topBarActions() },
            titleContent = topBarTitleContent,
            aliveScreenKeys = aliveScreenKeys,
        )

    // Main app container
    Box(modifier = Modifier.fillMaxSize().background(Color.Transparent)) {
        DisposableEffect(packageManager) {
            val listener = PackageManager.ToolPkgRuntimeChangeListener { _ ->
                navigationRevision += 1
            }
            packageManager.addToolPkgRuntimeChangeListener(listener)
            onDispose {
                packageManager.removeToolPkgRuntimeChangeListener(listener)
            }
        }
        DisposableEffect(routerState, navigationModel) {
            AppRouterGateway.install(
                handler = { routeId, args, source ->
                    val routeSpec = navigationModel.routesById[routeId] ?: return@install
                    isNavigatingBack = false
                    navigationTransitionSource =
                        if (source == RouteEntrySource.DRAWER) NavigationTransitionSource.DRAWER
                        else NavigationTransitionSource.DEFAULT
                    routerState.navigate(routeId = routeId, args = args, source = source, routeSpec = routeSpec)
                },
                reset = { routeId, args, source ->
                    navigationModel.routesById[routeId] ?: return@install
                    isNavigatingBack = false
                    navigationTransitionSource =
                        if (source == RouteEntrySource.DRAWER) NavigationTransitionSource.DRAWER
                        else NavigationTransitionSource.DEFAULT
                    routerState.resetTo(
                        com.ai.assistance.operit.ui.main.navigation.RouteEntry(
                            routeId = routeId,
                            args = args,
                            source = source
                        )
                    )
                }
            )
            AppRouteDiscoveryGateway.install {
                navigationModel.routes
            }
            onDispose {
                AppRouterGateway.clear()
                AppRouteDiscoveryGateway.clear()
            }
        }
        // Kept as one value, so the review details reading it are not redrawn on every recomposition.
        val openToolPermissions by rememberUpdatedState { navigateTo(Screen.ToolPermission) }
        val toolPermissionsEntry = remember {
            com.ai.assistance.operit.ui.permissions.ToolPermissionsEntry(orbit = false, open = { openToolPermissions() }, hint = null)
        }
        CompositionLocalProvider(
            LocalAppNavigationModel provides navigationModel,
            LocalActiveRouteId provides remember(routerState) { { routerState.currentEntry.instanceId } },
            LocalRouteBackGuardRegistry provides routeBackGuardRegistry,
            LocalTopBarActions provides { actions: @Composable RowScope.() -> Unit ->
                topBarActions = actions
            },
            LocalTopBarTitleContent provides { titleContent ->
                topBarTitleContent = titleContent
            },
            com.ai.assistance.operit.ui.permissions.LocalToolPermissionsEntry provides toolPermissionsEntry,
            LocalOrbitHomeShown provides reportOrbitHome,
        ) {
            if (useTabletLayout) {
                // Tablet layout
                TabletLayout(
                    selectedItem = selectedItem,
                    isTabletSidebarExpanded = sidebarExpanded,
                    navItems = navItems,
                    pluginSidebarEntries = pluginSidebarEntries,
                    selectedRouteId = currentRouteEntry.routeId,
                    isNetworkAvailable = isNetworkAvailable,
                    networkType = networkType,
                    scope = scope,
                    drawerState = drawerState,
                    tabletSidebarWidth = tabletSidebarWidth,
                    collapsedTabletSidebarWidth = if (inOrbit) 0.dp else collapsedTabletSidebarWidth,
                    hideWhenCollapsed = inOrbit,
                    onDrawerItemSelected = { screen ->
                        navigateTo(screen, fromDrawer = true)
                    },
                    onNavigationEntrySelected = ::navigateToNavigationEntry,
                    content = { appContent(appContentInputs) },
                )
            } else {
                // Phone layout
                PhoneLayout(
                    currentScreen = currentScreen,
                    selectedItem = selectedItem,
                    navItems = navItems,
                    pluginSidebarEntries = pluginSidebarEntries,
                    selectedRouteId = currentRouteEntry.routeId,
                    isNetworkAvailable = isNetworkAvailable,
                    networkType = networkType,
                    drawerWidth = drawerWidth,
                    scope = scope,
                    drawerState = drawerState,
                    enableNavigationAnimation = enableNavigationAnimation,
                    onDrawerItemSelected = { screen ->
                        navigateTo(screen, fromDrawer = true)
                    },
                    onNavigationEntrySelected = ::navigateToNavigationEntry,
                    content = { appContent(appContentInputs) },
                )
            }
        }
        com.ai.assistance.operit.pet.PetCompanionHost()
        PermissionCircuitBreakerDialogHost()
    }
}
