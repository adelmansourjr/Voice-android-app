// file: app/src/main/java/com/example/voice/MainActivity.kt
package com.example.voice

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.* // ktlint-disable no-wildcard-imports
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.* // ktlint-disable no-wildcard-imports
import androidx.compose.runtime.* // ktlint-disable no-wildcard-imports
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.voice.auth.AuthGate
import com.example.voice.comments.CommentsScreen
import com.example.voice.core.navigation.Routes
import com.example.voice.home.HomeScreen
import com.example.voice.notifications.NotificationsScreen
import com.example.voice.notifications.NotificationsStore
import com.example.voice.notifications.NotificationsSystemNotifier
import com.example.voice.notifications.NotificationsWork
import com.example.voice.profile.FollowRelationsScreen
import com.example.voice.profile.ProfileScreen
import com.example.voice.profile.RelationMode
import com.example.voice.profile.UserProfileScreen
import com.example.voice.settings.AppearanceStore
import com.example.voice.settings.BlockedUsersScreen
import com.example.voice.settings.SettingsScreen
import com.example.voice.ui.theme.VOICETheme
import com.example.voice.upload.UploadScreen
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase

class MainActivity : ComponentActivity() {

    companion object {
        private const val FORCE_SIGN_OUT_ON_BOOT = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        /*
         main activity lifecycle entry point
         responsibilities
         - perform any optional boot time actions such as force sign out for testing
         - enable edge to edge rendering so content can draw under system bars
         - set compose content and wire theme and appearance preferences
        */

        if (FORCE_SIGN_OUT_ON_BOOT) Firebase.auth.signOut()

        // ---- IMPORTANT (keyboard / comments gap) ----
        // We force the window NOT to "resize" the root view when the keyboard shows.
        // Why: if the OS resizes (adjustResize) AND Compose adds IME insets somewhere,
        // you can get a "double lift" (big white gap) like your screenshot.
        //
        // With ADJUST_NOTHING, the window height stays stable and your UI should rely on
        // Compose IME insets where needed (we’ll handle that in the comments steps next).
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        // opt in to edge to edge so the ui can decide how to respect system bars
        enableEdgeToEdge()

        // set the compose content root and apply the app theme
        setContent {
            val ctx = LocalContext.current
            // observe a persisted appearance override that lets users force dark mode
            val forceDark by AppearanceStore.forceDarkFlow(ctx).collectAsState(initial = false)
            // apply the theme and then launch the app root composable
            VOICETheme(darkTheme = forceDark) { AppRoot(forceDark = forceDark) }
        }
    }
}

/* ============================== ROOT ============================== */

@Composable
private fun AppRoot(forceDark: Boolean) {
    /*
     app root composable
     responsibilities
     - gate access behind authentication while allowing a guest mode for quick exploration
     - pass the chosen theme mode down so the auth gate can apply consistent styling
     - when authentication succeeds navigate into the main root navigation
    */
    AuthGate(
        enableGuest = true,
        forceDark = forceDark,
        onAuthenticated = { RootNav() }
    )
}

/* ============================== MAIN (TABBED) NAV ============================== */

private enum class Tab(val route: String, val label: String) {
    Home(Routes.HOME, "Home"),
    Upload(Routes.UPLOAD, "Record"),
    Profile(Routes.PROFILE, "Profile")
}

@Composable
private fun RootNav() {
    val nav = rememberNavController()
    val context = LocalContext.current

    val pushEnabled by NotificationsStore.pushEnabledFlow(context).collectAsState(initial = true)
    val askedPostNotifs by NotificationsStore.postNotificationsAskedFlow(context)
        .collectAsState(initial = false)

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { /* no-op */ }
    )

    /*
     permission launcher used to request post notifications permission on android 13+
     this is kept here to allow the nav layer to trigger the system dialog when needed
    */

    /*
     ask for runtime post notification permission when appropriate
     behavior
     - only run when push notifications are enabled in preferences
     - only run on android 13 and newer where the runtime permission exists
     - check current permission state and only show the system dialog once per user decision
     - record that the question was asked to avoid repeated prompts
    */
    LaunchedEffect(pushEnabled, askedPostNotifs) {
        if (!pushEnabled) return@LaunchedEffect
        if (Build.VERSION.SDK_INT < 33) return@LaunchedEffect

        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted && !askedPostNotifs) {
            NotificationsStore.setPostNotificationsAsked(context, true)
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /*
     schedule background notification work and ensure channels exist
     this runs once when the nav composition enters the composition tree
     notifications setup is separated from permission flow to keep responsibilities clear
    */
    LaunchedEffect(Unit) {
        NotificationsSystemNotifier.ensureChannel(context)
        NotificationsWork.schedule(context)
    }

    val scheme = MaterialTheme.colorScheme
    val localScheme = scheme.copy(
        secondary = Color(0xFFEA4335),
        onSecondary = Color.White
    )

    /*
     device size heuristics
     rationale
     - a few ui elements need to be smaller on very compact devices to avoid cramped layouts
     - screen width and height thresholds are conservative heuristics tuned for small phones
     - the bottom bar visible height is reduced on compact phones to preserve vertical space
    */
    val cfg = LocalConfiguration.current
    val isCompactPhone = cfg.screenWidthDp < 360 || cfg.screenHeightDp < 700
    val barVisibleHeight = if (isCompactPhone) 50.dp else 64.dp

    // layout direction used to compute start and end paddings for proper rtl support
    val layoutDir = LocalLayoutDirection.current

    MaterialTheme(colorScheme = localScheme) {
        Scaffold(
            // Don’t let Scaffold inject system bar insets into content padding (we handle it).
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                val currentRoute = nav.currentBackStackEntryAsState().value?.destination?.route
                AppTabBar(
                    currentRoute = currentRoute,
                    onHome = { nav.navigateSingleTop(Tab.Home.route) },
                    onUpload = { nav.navigateSingleTop(Tab.Upload.route) },
                    onProfile = { nav.navigateSingleTop(Tab.Profile.route) },
                    compact = isCompactPhone,
                    barVisibleHeight = barVisibleHeight
                )
            }
        ) { inner ->

            /*
             use only the visible bar height as bottom content padding
             reasoning
             - scaffold inner padding can include system insets by default
             - we manage system bars explicitly so use a fixed bottom padding here
            */
            val contentPadding = PaddingValues(
                start = inner.calculateStartPadding(layoutDir),
                top = inner.calculateTopPadding(),
                end = inner.calculateEndPadding(layoutDir),
                bottom = barVisibleHeight
            )

            NavHost(
                navController = nav,
                startDestination = Tab.Home.route,
                modifier = Modifier.fillMaxSize()
            ) {
                /*
                 home tab composable route
                 passes content padding so the home screen can layout around the bottom bar
                */
                composable(Tab.Home.route) {
                    HomeScreen(
                        innerPadding = contentPadding,
                        onOpenNotifications = { nav.navigate(Routes.NOTIFICATIONS) },
                        onAvatarClick = { userId ->
                            val me = Firebase.auth.currentUser?.uid
                            if (me != null && me == userId) nav.navigateSingleTop(Tab.Profile.route)
                            else nav.navigate("userProfile/$userId")
                        },
                        onOpenPost = { authorUid, memoId ->
                            val me = Firebase.auth.currentUser?.uid
                            if (me != null && authorUid != null && authorUid == me) {
                                nav.navigate("${Routes.PROFILE}?highlightMemoId=$memoId")
                            } else if (!authorUid.isNullOrBlank()) {
                                nav.navigate("userProfile/$authorUid?highlightMemoId=$memoId")
                            } else {
                                nav.navigate("${Routes.PROFILE}?highlightMemoId=$memoId")
                            }
                        },
                        onOpenComments = { memoId -> nav.navigate(Routes.commentsRoute(memoId)) }
                    )
                }

                /*
                 upload tab composable route
                 provides the same content padding so the upload screen places controls above the bar
                */
                composable(Tab.Upload.route) { UploadScreen(innerPadding = contentPadding) }

                /*
                 profile tab composable route
                 the profile screen can navigate to settings and notifications using the provided callbacks
                */
                composable(Tab.Profile.route) {
                    ProfileScreen(
                        innerPadding = contentPadding,
                        highlightMemoId = null,
                        onNavigateToSettings = { nav.navigate(Routes.SETTINGS) },
                        onNavigateToNotifications = { nav.navigate(Routes.NOTIFICATIONS) },
                        onNavigateToProfile = { userId -> nav.navigate("userProfile/$userId") },
                        onOpenComments = { memoId -> nav.navigate(Routes.commentsRoute(memoId)) },
                        onOpenFollowList = { type, ownerUid -> nav.navigate(Routes.followListRoute(ownerUid, type)) }
                    )
                }

                composable(
                    route = Routes.PROFILE_WITH_HIGHLIGHT,
                    arguments = listOf(
                        navArgument("highlightMemoId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        }
                    )
                ) {
                    val highlightMemoId = it.arguments?.getString("highlightMemoId")
                    ProfileScreen(
                        innerPadding = contentPadding,
                        highlightMemoId = highlightMemoId,
                        onNavigateToSettings = { nav.navigate(Routes.SETTINGS) },
                        onNavigateToNotifications = { nav.navigate(Routes.NOTIFICATIONS) },
                        onNavigateToProfile = { userId -> nav.navigate("userProfile/$userId") },
                        onOpenComments = { memoId -> nav.navigate(Routes.commentsRoute(memoId)) },
                        onOpenFollowList = { type, ownerUid -> nav.navigate(Routes.followListRoute(ownerUid, type)) }
                    )
                }

                /* settings route */
                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        onBack = { nav.popBackStack() },
                        onOpenNotifications = { nav.navigate(Routes.NOTIFICATIONS) },
                        onOpenBlockedUsers = { nav.navigate(Routes.BLOCKED_USERS) }
                    )
                }

                /* blocked users route */
                composable(Routes.BLOCKED_USERS) {
                    BlockedUsersScreen(
                        onBack = { nav.popBackStack() },
                        onOpenProfile = { uid -> nav.navigate("userProfile/$uid") }
                    )
                }

                /* notifications route */
                composable(Routes.NOTIFICATIONS) {
                    NotificationsScreen(
                        onBack = { nav.popBackStack() },
                        onOpenFollowerProfile = { uid -> nav.navigate("userProfile/$uid") },
                        onOpenLikedMemo = { memoId -> nav.navigate("${Routes.PROFILE}?highlightMemoId=$memoId") },
                        onOpenCommentThread = { memoId, commentId, replyId ->
                            nav.navigate(Routes.commentsRoute(memoId, commentId, replyId))
                        }
                    )
                }

                /* user profile with optional highlight route */
                composable(
                    route = Routes.USER_PROFILE_WITH_HIGHLIGHT,
                    arguments = listOf(
                        navArgument("highlightMemoId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        }
                    )
                ) {
                    val userId = it.arguments?.getString("userId") ?: return@composable
                    val highlightMemoId = it.arguments?.getString("highlightMemoId")
                    UserProfileScreen(
                        userUid = userId,
                        highlightMemoId = highlightMemoId,
                        onBack = { nav.popBackStack() },
                        onOpenComments = { memoId -> nav.navigate(Routes.commentsRoute(memoId)) },
                        onOpenFollowList = { type, ownerUid -> nav.navigate(Routes.followListRoute(ownerUid, type)) }
                    )
                }

                /* user profile route without highlight */
                composable(Routes.USER_PROFILE) {
                    val userId = it.arguments?.getString("userId") ?: return@composable
                    UserProfileScreen(
                        userUid = userId,
                        highlightMemoId = null,
                        onBack = { nav.popBackStack() },
                        onOpenComments = { memoId -> nav.navigate(Routes.commentsRoute(memoId)) },
                        onOpenFollowList = { type, ownerUid -> nav.navigate(Routes.followListRoute(ownerUid, type)) }
                    )
                }

                /* comments thread route with optional comment and reply ids */
                composable(
                    route = Routes.COMMENTS,
                    arguments = listOf(
                        navArgument("memoId") { type = NavType.StringType },
                        navArgument("commentId") { type = NavType.StringType; nullable = true; defaultValue = null },
                        navArgument("replyId") { type = NavType.StringType; nullable = true; defaultValue = null }
                    )
                ) { backStack ->
                    val memoId = backStack.arguments?.getString("memoId") ?: return@composable
                    val commentId = backStack.arguments?.getString("commentId")
                    val replyId = backStack.arguments?.getString("replyId")
                    CommentsScreen(
                        memoId = memoId,
                        highlightCommentId = commentId,
                        highlightReplyId = replyId,
                        innerPadding = contentPadding,
                        onBack = { nav.popBackStack() },
                        onOpenProfile = { userId ->
                            val me = Firebase.auth.currentUser?.uid
                            if (me != null && me == userId) nav.navigateSingleTop(Tab.Profile.route)
                            else nav.navigate("userProfile/$userId")
                        }
                    )
                }

                /* follow list showing followers or following depending on argument */
                composable(Routes.FOLLOW_LIST) { backStack ->
                    val ownerUid = backStack.arguments?.getString("ownerUid") ?: return@composable
                    val typeArg = backStack.arguments?.getString("type")?.lowercase()
                    val defaultType =
                        if (typeArg == "followers") RelationMode.FOLLOWERS else RelationMode.FOLLOWING

                    FollowRelationsScreen(
                        targetUid = ownerUid,
                        mode = defaultType,
                        onBack = { nav.popBackStack() },
                        onOpenProfile = { userId -> nav.navigate("userProfile/$userId") }
                    )
                }
            }
        }
    }
}

/* ---------------- Flat Bottom Bar (blends into white background) ---------------- */

@Composable
private fun AppTabBar(
    currentRoute: String?,
    onHome: () -> Unit,
    onUpload: () -> Unit,
    onProfile: () -> Unit,
    compact: Boolean,
    barVisibleHeight: androidx.compose.ui.unit.Dp
) {
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val reserveBottom = if (navBarBottom > 0.dp) navBarBottom else 0.dp

    val bg = MaterialTheme.colorScheme.background
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)

    // whole bottomBar area is just "page background"
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(barVisibleHeight + reserveBottom)
            .background(bg)
    ) {
        // thin top divider to separate feed from bar (no pill, no shadow)
        Divider(color = divider, thickness = 1.dp)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(barVisibleHeight)
                .padding(horizontal = if (compact) 12.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            AppTabButton(
                icon = Icons.Filled.Home,
                label = Tab.Home.label,
                selected = currentRoute?.startsWith(Tab.Home.route) == true,
                onClick = onHome,
                compact = compact
            )

            MicCenterTab(
                label = Tab.Upload.label,
                selected = currentRoute?.startsWith(Tab.Upload.route) == true,
                onClick = onUpload,
                compact = compact
            )

            AppTabButton(
                icon = Icons.Filled.Person,
                label = Tab.Profile.label,
                selected = currentRoute?.startsWith(Tab.Profile.route) == true,
                onClick = onProfile,
                compact = compact
            )
        }

        // reserve system nav area BELOW; same background so it visually “disappears”
        if (reserveBottom > 0.dp) Spacer(Modifier.height(reserveBottom))
    }
}

@Composable
private fun AppTabButton(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    compact: Boolean = false
) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.0f else 0.97f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "tab-scale"
    )
    val tint by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.secondary
        else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(180),
        label = "tab-color"
    )

    TextButton(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = tint),
        contentPadding = if (compact) PaddingValues(horizontal = 10.dp, vertical = 2.dp)
        else PaddingValues(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.graphicsLayer(scaleX = scale, scaleY = scale)
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(if (compact) 22.dp else 24.dp)
            )
            if (!compact) {
                Spacer(Modifier.height(4.dp))
                Text(text = label, style = MaterialTheme.typography.labelSmall, color = tint)
            }
        }
    }
}

/* -------- Center Mic Tab (kept circular; bar itself is flat) -------- */
@Composable
private fun MicCenterTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    compact: Boolean = false
) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.02f else 1.0f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "mic-scale"
    )

    FilledIconButton(
        onClick = onClick,
        shape = CircleShape,
        modifier = Modifier
            .size(if (compact) 40.dp else 52.dp)
            .graphicsLayer(scaleX = scale, scaleY = scale),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.onSecondary
        )
    ) {
        Icon(
            Icons.Filled.Mic,
            contentDescription = label,
            modifier = Modifier.size(if (compact) 20.dp else 24.dp)
        )
    }
}

private fun NavHostController.navigateSingleTop(route: String) {
    runCatching { popBackStack(Tab.Home.route, inclusive = false) }

    navigate(route) {
        launchSingleTop = true
        restoreState = true
        popUpTo(Tab.Home.route) {
            inclusive = false
            saveState = true
        }
    }
}