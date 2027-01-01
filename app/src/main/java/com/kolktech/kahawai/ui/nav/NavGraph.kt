package com.kolktech.kahawai.ui.nav

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.navigation.NavHostController
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.kolktech.kahawai.KahawaiApp
import kotlinx.coroutines.launch
import com.kolktech.kahawai.data.network.apiJson
import com.kolktech.kahawai.data.repository.AuthRepository
import com.kolktech.kahawai.data.repository.CatalogRepository
import com.kolktech.kahawai.ui.detail.DetailScreen
import com.kolktech.kahawai.ui.detail.SeasonFilter
import com.kolktech.kahawai.ui.home.HomeScreen
import com.kolktech.kahawai.ui.library.LibraryScreen
import com.kolktech.kahawai.ui.login.LoginScreen
import com.kolktech.kahawai.ui.player.PlaybackPrefetch
import com.kolktech.kahawai.ui.player.PlayerScreen
import com.kolktech.kahawai.ui.search.SearchScreen
import com.kolktech.kahawai.ui.settings.SeekingSettingsScreen
import com.kolktech.kahawai.ui.settings.SettingsScreen
import com.kolktech.kahawai.ui.setup.ServerSetupScreen

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private object Routes {
    /// "No subtitle" on the player route. NOT -1: the hub numbers embedded
    /// subtitle tracks NEGATIVELY (a listing reads e.g. [1, 2, -1, -2]), so
    /// -1 is a real track id and the old sentinel silently swallowed every
    /// embedded pick on its way into the player. Long.MIN_VALUE cannot
    /// collide with an id the hub issues.
    const val NO_SUBTITLE_TRACK = Long.MIN_VALUE

    const val SETUP = "setup"
    const val LOGIN = "login"
    const val HOME = "home"
    const val SEARCH = "search"
    const val SETTINGS = "settings"
    const val SETTINGS_PLAYER_SEEKING = "settings_player_seeking"
    const val LIBRARY = "library/{libraryId}?name={name}"
    const val DETAIL = "detail/{itemId}?library={library}&season={season}"
    const val PLAYER =
        "player/{itemId}?startMs={startMs}&audioTrack={audioTrack}&subtitleTrack={subtitleTrack}" +
            "&subtitleLang={subtitleLang}&library={library}&prefetch={prefetch}"
    fun library(libraryId: String, name: String) = "library/$libraryId?name=${Uri.encode(name)}"
    /// [libraryId] is carried the way the web client carries it in the
    /// URL, and is required rather than optional: every catalogue route is
    /// library-scoped now, so an item id on its own names nothing the hub
    /// can serve. It is also the only route to the media type the
    /// account's track preferences are keyed by (see TrackChoice).
    fun detail(itemId: String, libraryId: String) = "detail/$itemId?library=$libraryId"
    /// A show's page narrowed to one season's episodes. [season] is null
    /// for the episodes that carry no season number, which is why the
    /// argument is a string: "no season number" and "not narrowed at all"
    /// (the argument left off, see [detail]) are different pages.
    fun season(itemId: String, libraryId: String, season: Int?) =
        "detail/$itemId?library=$libraryId&season=${season ?: UNNUMBERED_SEASON}"
    const val UNNUMBERED_SEASON = "none"
    /// [prefetch] rides along only from a Detail-screen Play press, which
    /// already ran the QUERY this saves the player from repeating (see
    /// PlaybackPrefetch) — null for auto-advance/"<"/">, which have no
    /// such lead time and fall back to the player querying it itself.
    /// Kept last in the query string and JSON-then-percent-encoded as a
    /// whole so its own `&`/`=` characters can never be mistaken for a
    /// route delimiter.
    fun player(itemId: String, startMs: Long, audioTrack: Int, subtitleTrackId: Long?, libraryId: String, prefetch: PlaybackPrefetch? = null) =
        "player/$itemId?startMs=$startMs&audioTrack=$audioTrack&subtitleTrack=${subtitleTrackId ?: NO_SUBTITLE_TRACK}" +
            "&library=$libraryId" +
            "&prefetch=${prefetch?.let { Uri.encode(apiJson.encodeToString(PlaybackPrefetch.serializer(), it)) }.orEmpty()}"
    /// Another episode of the show the player is on (auto-advance, the
    /// in-player episode buttons). Carries the subtitle LANGUAGE rather
    /// than a track id: the hub numbers tracks by position within each
    /// file, so the same id in the next episode can be another language.
    /// Null leaves that episode to the remembered preferences.
    fun episodePlayer(itemId: String, startMs: Long, subtitleLanguage: String?, libraryId: String) =
        "player/$itemId?startMs=$startMs&audioTrack=-1&subtitleLang=${Uri.encode(subtitleLanguage.orEmpty())}&library=$libraryId"
}

@Composable
fun KahawaiNavGraph(app: KahawaiApp, modifier: Modifier = Modifier) {
    // Token hydration (disk read + Keystore decrypt) runs off the main
    // thread now (see TokenStore.hydrated) instead of blocking process
    // startup, so the very first composition here can land before it's
    // done. Waiting on it — rather than reading hasTokens early and
    // risking a false "logged out" — costs at most a brief spinner
    // instead of a login-screen flash for a session that's actually
    // still valid.
    var tokensReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        app.tokenStore.hydrated.await()
        tokensReady = true
    }
    if (!tokensReady) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val navController: NavHostController = rememberNavController()
    val catalogRepository = remember { CatalogRepository() }
    val authRepository = remember { AuthRepository() }
    val coroutineScope = rememberCoroutineScope()
    val start = when {
        app.serverConfigStore.baseUrl == null -> Routes.SETUP
        !app.tokenStore.hasTokens -> Routes.LOGIN
        else -> Routes.HOME
    }
    // A 401 that survived TokenAuthenticator's own refresh attempt means
    // the refresh token is gone too — no request will succeed until the
    // user signs in again. Tokens are usually already cleared by then
    // (TokenAuthenticator does it on a failed refresh), but clear here
    // too so a bare invalid-access-token-with-no-refresh-token case
    // (never hits that refresh path at all) is covered as well.
    val onSessionExpired: () -> Unit = {
        coroutineScope.launch { app.tokenStore.clear() }
        navController.navigate(Routes.LOGIN) { popUpTo(0) { inclusive = true } }
    }
    // User-initiated logout (menu item): revoke the refresh family
    // server-side before dropping local tokens, so the hub's login row
    // doesn't outlive this session. Best-effort — an unreachable hub or
    // an already-invalid token shouldn't block clearing local state.
    val onLogout: () -> Unit = {
        coroutineScope.launch {
            app.tokenStore.refreshToken?.let { refreshToken ->
                runCatching { authRepository.logout(refreshToken) }
            }
            app.tokenStore.clear()
        }
        navController.navigate(Routes.LOGIN) { popUpTo(0) { inclusive = true } }
    }

    // The home buttons on detail pages and in the player: drop everything
    // above Home in one step instead of walking back through each
    // series/season/episode entry.
    val onHome: () -> Unit = { navController.popBackStack(Routes.HOME, inclusive = false) }

    // Every screen keeps out of the display cutout (and any visible bars)
    // EXCEPT the player: video should use the whole panel, cutout
    // included, so its route skips safeDrawingPadding entirely.
    //
    // Compose's safeDrawingPadding() below only controls content padding
    // *inside* the window — it does nothing about whether the window
    // itself is allowed to draw into the cutout area at all. That's a
    // separate, window-level permission (layoutInDisplayCutoutMode),
    // which Android only grants when explicitly set to SHORT_EDGES/ALWAYS;
    // left at the default, the system reserves a margin around the
    // cutout regardless of what Compose does. So reserveNotchSpace has to
    // toggle both: the window's cutout mode here (skipped on the player's
    // own route, which always forces SHORT_EDGES for the duration of
    // playback via its own DisposableEffect, then restores whatever this
    // effect had set) and the Compose-side padding below.
    //
    // Held as Compose state here (rather than read straight from the
    // store each time) so SettingsScreen flipping it recomposes
    // this graph immediately — both effects below rerun on the same
    // frame, on whatever screen is currently showing, instead of only
    // taking effect after the next route change.
    var reserveNotchSpace by remember { mutableStateOf(app.appSettingsStore.reserveNotchSpace) }
    val onReserveNotchSpaceChange: (Boolean) -> Unit = {
        reserveNotchSpace = it
        app.appSettingsStore.reserveNotchSpace = it
    }
    val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
    val context = LocalContext.current
    LaunchedEffect(currentRoute, reserveNotchSpace) {
        if (currentRoute != Routes.PLAYER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.findActivity()?.window?.let { window ->
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = if (reserveNotchSpace) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }
        }
    }
    // safeDrawingPadding() both pads AND consumes the safeDrawing insets,
    // so screens further down the tree (a Scaffold's TopAppBar, which
    // reserves this same inset by default) see nothing left to pad for
    // and don't add their own margin on top. Turning the setting off has
    // to consume those insets too — with a bare `modifier` here, every
    // Scaffold-based screen would just fall back to applying its own
    // default inset padding, and the toggle would look like it does
    // nothing on any screen with a TopAppBar (only screens with no
    // Scaffold at all, e.g. Detail, would visibly react).
    val insetsModifier = when {
        currentRoute == Routes.PLAYER -> modifier
        reserveNotchSpace -> modifier.safeDrawingPadding()
        else -> modifier.consumeWindowInsets(WindowInsets.safeDrawing)
    }
    // No animated transitions anywhere in the graph — every route cuts
    // instantly instead of the library's default 700ms cross-fade.
    NavHost(
        navController = navController,
        startDestination = start,
        modifier = insetsModifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
    ) {
        composable(Routes.SETUP) {
            ServerSetupScreen(
                serverConfigStore = app.serverConfigStore,
                tokenStore = app.tokenStore,
                onReady = {
                    val dest = if (app.tokenStore.hasTokens) Routes.HOME else Routes.LOGIN
                    navController.navigate(dest) { popUpTo(Routes.SETUP) { inclusive = true } }
                },
            )
        }
        composable(Routes.LOGIN) {
            LoginScreen(
                tokenStore = app.tokenStore,
                onLoggedIn = {
                    navController.navigate(Routes.HOME) { popUpTo(Routes.LOGIN) { inclusive = true } }
                },
            )
        }
        composable(Routes.HOME) {
            HomeScreen(
                repo = catalogRepository,
                onOpenItem = { itemId, libraryId -> navController.navigate(Routes.detail(itemId, libraryId)) },
                // Continue-watching and up-next cards. Stacks an episode's
                // series and season under it, so "back" from the episode
                // lands on its season's list, and back again on the series
                // screen, rather than straight back on Home. Whether the
                // series has seasons to choose between isn't known from
                // here; a season page that turns out to be redundant steps
                // aside by itself (see DetailScreen).
                onOpenFeedItem = { item ->
                    item.parentId?.let { parentId ->
                        navController.navigate(Routes.detail(parentId, item.libraryId))
                        if (item.kind == "episode") {
                            navController.navigate(Routes.season(parentId, item.libraryId, item.season))
                        }
                    }
                    navController.navigate(Routes.detail(item.id, item.libraryId))
                },
                onOpenLibrary = { id, name -> navController.navigate(Routes.library(id, name)) },
                onSearch = { navController.navigate(Routes.SEARCH) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onLogout = onLogout,
                onSessionExpired = onSessionExpired,
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                appSettingsStore = app.appSettingsStore,
                serverConfigStore = app.serverConfigStore,
                tokenStore = app.tokenStore,
                reserveNotchSpace = reserveNotchSpace,
                onReserveNotchSpaceChange = onReserveNotchSpaceChange,
                onBack = { navController.popBackStack() },
                onOpenSeeking = { navController.navigate(Routes.SETTINGS_PLAYER_SEEKING) },
                onChangeServer = {
                    navController.navigate(Routes.SETUP) { popUpTo(0) { inclusive = true } }
                },
            )
        }
        composable(Routes.SETTINGS_PLAYER_SEEKING) {
            SeekingSettingsScreen(
                appSettingsStore = app.appSettingsStore,
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.SEARCH) {
            SearchScreen(
                repo = catalogRepository,
                onOpenItem = { itemId, libraryId -> navController.navigate(Routes.detail(itemId, libraryId)) },
                onBack = { navController.popBackStack() },
                onSessionExpired = onSessionExpired,
            )
        }
        composable(
            Routes.LIBRARY,
            arguments = listOf(
                navArgument("libraryId") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStackEntry ->
            val libraryId = backStackEntry.arguments?.getString("libraryId") ?: return@composable
            val name = backStackEntry.arguments?.getString("name").orEmpty()
            LibraryScreen(
                libraryId = libraryId,
                libraryName = name,
                repo = catalogRepository,
                onOpenItem = { itemId, libraryId -> navController.navigate(Routes.detail(itemId, libraryId)) },
                onBack = { navController.popBackStack() },
                onSessionExpired = onSessionExpired,
            )
        }
        composable(
            Routes.DETAIL,
            arguments = listOf(
                navArgument("itemId") { type = NavType.StringType },
                navArgument("library") { type = NavType.StringType; defaultValue = "" },
                navArgument("season") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { backStackEntry ->
            val itemId = backStackEntry.arguments?.getString("itemId") ?: return@composable
            val libraryId = backStackEntry.arguments?.getString("library")
                ?.takeIf { it.isNotEmpty() } ?: return@composable
            val season = backStackEntry.arguments?.getString("season")?.let {
                SeasonFilter(if (it == Routes.UNNUMBERED_SEASON) null else it.toIntOrNull() ?: return@composable)
            }
            DetailScreen(
                itemId = itemId,
                libraryId = libraryId,
                season = season,
                repo = catalogRepository,
                onOpenSeason = { number -> navController.navigate(Routes.season(itemId, libraryId, number)) },
                onOpenItem = { childId, childLibraryId -> navController.navigate(Routes.detail(childId, childLibraryId)) },
                onPlay = { playId, startMs, audioTrack, subtitleTrackId, prefetch ->
                    navController.navigate(Routes.player(playId, startMs, audioTrack, subtitleTrackId, libraryId, prefetch))
                },
                // Through the episode's own page, so the stack is the same
                // as having opened it and pressed Play: back from the
                // player lands on the episode, and the player's next-episode
                // rewrite (which replaces the topmost detail entry) replaces
                // that rather than this season page.
                onPlayEpisode = { episodeId, startMs ->
                    navController.navigate(Routes.detail(episodeId, libraryId))
                    navController.navigate(Routes.player(episodeId, startMs, -1, null, libraryId))
                },
                onBack = { navController.popBackStack() },
                onHome = onHome,
                onSessionExpired = onSessionExpired,
            )
        }
        composable(
            Routes.PLAYER,
            arguments = listOf(
                navArgument("itemId") { type = NavType.StringType },
                navArgument("startMs") { type = NavType.LongType; defaultValue = 0L },
                navArgument("audioTrack") { type = NavType.IntType; defaultValue = -1 },
                navArgument("subtitleTrack") {
                    type = NavType.LongType
                    defaultValue = Routes.NO_SUBTITLE_TRACK
                },
                navArgument("subtitleLang") { type = NavType.StringType; defaultValue = "" },
                navArgument("library") { type = NavType.StringType; defaultValue = "" },
                navArgument("prefetch") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStackEntry ->
            val itemId = backStackEntry.arguments?.getString("itemId") ?: return@composable
            val startMs = backStackEntry.arguments?.getLong("startMs") ?: 0L
            val audioTrack = backStackEntry.arguments?.getInt("audioTrack") ?: -1
            val subtitleTrack =
                backStackEntry.arguments?.getLong("subtitleTrack") ?: Routes.NO_SUBTITLE_TRACK
            val subtitleLang = backStackEntry.arguments?.getString("subtitleLang")?.takeIf { it.isNotEmpty() }
            // An episode is in the same library as the one that opened it,
            // so this rides the whole way through a binge (see Routes.detail).
            val libraryId = backStackEntry.arguments?.getString("library")
                ?.takeIf { it.isNotEmpty() } ?: return@composable
            // Absent for auto-advance/"<"/">" (see Routes.player) — falls
            // back to null, which PlayerViewModel already treats as "query
            // it myself".
            val prefetch = backStackEntry.arguments?.getString("prefetch")?.takeIf { it.isNotEmpty() }?.let {
                runCatching { apiJson.decodeFromString(PlaybackPrefetch.serializer(), it) }.getOrNull()
            }
            PlayerScreen(
                itemId = itemId,
                startMs = startMs,
                appSettingsStore = app.appSettingsStore,
                initialAudioTrack = audioTrack,
                // Only the sentinel means "none" — a negative id is a real
                // embedded track (see Routes.NO_SUBTITLE_TRACK).
                initialSubtitleTrackId = subtitleTrack.takeIf { it != Routes.NO_SUBTITLE_TRACK },
                initialSubtitleLanguage = subtitleLang,
                libraryId = libraryId,
                prefetch = prefetch,
                onClose = { navController.popBackStack() },
                onHome = onHome,
                // Replaces both the current (just-finished) player entry
                // AND its episode's detail entry with the NEXT episode's
                // own detail entry, then stacks its player on top of that
                // — so "back" from episode N+1 lands on episode N+1's
                // detail screen, and back again lands on the season/series
                // screen the user started watching from, instead of
                // walking back through every previously-watched episode's
                // leftover detail entry.
                onNextEpisode = { nextItemId, subtitleLanguage ->
                    navController.navigate(Routes.detail(nextItemId, libraryId)) {
                        popUpTo(Routes.DETAIL) { inclusive = true }
                    }
                    navController.navigate(Routes.episodePlayer(nextItemId, 0L, subtitleLanguage, libraryId))
                },
                // Same back-stack rewrite as onNextEpisode, for any
                // episode picked from the player's episode list, opened
                // at its resume point.
                onPlayEpisode = { episodeItemId, episodeStartMs, subtitleLanguage ->
                    navController.navigate(Routes.detail(episodeItemId, libraryId)) {
                        popUpTo(Routes.DETAIL) { inclusive = true }
                    }
                    navController.navigate(Routes.episodePlayer(episodeItemId, episodeStartMs, subtitleLanguage, libraryId))
                },
            )
        }
    }
}
