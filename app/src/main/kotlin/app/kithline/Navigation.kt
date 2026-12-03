package app.kithline

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.kithline.feature.calls.CallActivity
import app.kithline.feature.calls.CallHistoryScreen
import app.kithline.feature.calls.RecordingsScreen
import app.kithline.feature.chat.ChatScreen
import app.kithline.feature.chat.ConversationsScreen
import app.kithline.feature.chat.MediaViewerScreen
import app.kithline.feature.chat.StarredScreen
import app.kithline.feature.contacts.ContactScreen
import app.kithline.feature.contacts.GroupScreen
import app.kithline.feature.contacts.NewGroupScreen
import app.kithline.feature.contacts.MyCodeScreen
import app.kithline.feature.contacts.NewChatScreen
import app.kithline.feature.settings.ConnectionScreen
import app.kithline.feature.settings.DevicesScreen
import app.kithline.feature.settings.SafetyScreen
import app.kithline.feature.settings.SettingsScreen

private object Routes {
    const val CHATS = "chats"
    const val CALLS = "calls"
    const val SETTINGS = "settings"
    const val CHAT = "chat/{id}"
    const val CONTACT = "contact/{id}"
    const val NEW = "new?code={code}"
    const val MY_CODE = "mycode"
    const val MEDIA = "media/{id}/{message}"
    const val STARRED = "starred"
    const val RECORDINGS = "recordings"
    const val DEVICES = "devices"
    const val SAFETY = "safety"
    const val CONNECTION = "connection"
    const val GROUP = "group/{id}"
    const val NEW_GROUP = "newgroup"

    fun chat(id: String) = "chat/${Uri.encode(id)}"
    fun contact(id: String) = "contact/${Uri.encode(id)}"
    fun group(id: String) = "group/${Uri.encode(id)}"
    fun media(id: String, message: String) = "media/${Uri.encode(id)}/${Uri.encode(message)}"
    fun new(code: String?) = if (code == null) "new" else "new?code=${Uri.encode(code)}"
}

private class Tab(val route: String, val label: Int, val icon: androidx.compose.ui.graphics.vector.ImageVector)

private val TABS = listOf(
    Tab(Routes.CHATS, R.string.tab_chats, Icons.AutoMirrored.Filled.Chat),
    Tab(Routes.CALLS, R.string.tab_calls, Icons.Filled.Call),
    Tab(Routes.SETTINGS, R.string.tab_settings, Icons.Filled.Settings),
)

private fun NavHostController.switchTo(route: String) = navigate(route) {
    popUpTo(graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

@Composable
fun MainNavigation(destination: Destination?, onDestinationHandled: () -> Unit, onConversationVisible: (String?) -> Unit) {
    val navigation = rememberNavController()
    val entry by navigation.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val visible by rememberUpdatedState(onConversationVisible)

    LaunchedEffect(entry) { visible(if (route == Routes.CHAT) entry?.arguments?.getString("id") else null) }
    LaunchedEffect(destination) {
        val target = destination ?: return@LaunchedEffect
        target.conversation?.let { navigation.navigate(Routes.chat(it)) { launchSingleTop = true } }
        target.contactCode?.let { navigation.navigate(Routes.new(it)) }
        onDestinationHandled()
    }

    // Moved, not rebuilt, when a fold or rotation switches between the bar and the rail.
    val graph = remember(navigation) { movableContentOf<Modifier> { modifier -> Graph(navigation, modifier) } }
    val showTabs = TABS.any { it.route == route }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 600.dp) {
            Row(Modifier.fillMaxSize()) {
                if (showTabs) {
                    NavigationRail {
                        TABS.forEach { tab ->
                            NavigationRailItem(
                                selected = route == tab.route, onClick = { navigation.switchTo(tab.route) },
                                icon = { Icon(tab.icon, null) }, label = { Text(stringResource(tab.label)) },
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f)) { graph(Modifier) }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    graph(if (showTabs) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier)
                }
                if (showTabs) {
                    NavigationBar {
                        TABS.forEach { tab ->
                            NavigationBarItem(
                                selected = route == tab.route, onClick = { navigation.switchTo(tab.route) },
                                icon = { Icon(tab.icon, null) }, label = { Text(stringResource(tab.label)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Graph(navigation: NavHostController, modifier: Modifier) {
    val context = LocalContext.current
    val back: () -> Unit = { navigation.popBackStack() }
    val openChat: (String) -> Unit = { navigation.navigate(Routes.chat(it)) { launchSingleTop = true } }
    val call: (String, Boolean) -> Unit = { peer, video -> CallActivity.start(context, peer, video) }
    val id = navArgument("id") { type = NavType.StringType }

    NavHost(navigation, startDestination = Routes.CHATS, modifier = modifier) {
        composable(Routes.CHATS) {
            ConversationsScreen(
                onOpen = openChat,
                onNewChat = { navigation.navigate(Routes.new(null)) },
                onStarred = { navigation.navigate(Routes.STARRED) },
            )
        }
        composable(Routes.CALLS) {
            CallHistoryScreen(onCall = call, onOpenChat = openChat, onRecordings = { navigation.navigate(Routes.RECORDINGS) })
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                versionName = BuildConfig.VERSION_NAME,
                onMyCode = { navigation.navigate(Routes.MY_CODE) },
                onDevices = { navigation.navigate(Routes.DEVICES) },
                onSafety = { navigation.navigate(Routes.SAFETY) },
                onConnection = { navigation.navigate(Routes.CONNECTION) },
            )
        }
        composable(Routes.CHAT, arguments = listOf(id)) {
            ChatScreen(
                onBack = back,
                onContact = { navigation.navigate(Routes.contact(it)) },
                onGroup = { navigation.navigate(Routes.group(it)) },
                onCall = call,
                onOpenMedia = { conversation, message -> navigation.navigate(Routes.media(conversation, message)) },
            )
        }
        composable(Routes.CONTACT, arguments = listOf(id)) { ContactScreen(onBack = back) }
        composable(Routes.GROUP, arguments = listOf(id)) {
            GroupScreen(onBack = back, onContact = { navigation.navigate(Routes.contact(it)) }, onDeleted = { navigation.popBackStack(Routes.CHATS, false) })
        }
        composable(Routes.NEW_GROUP) {
            NewGroupScreen(onBack = back, onCreated = { chat -> navigation.navigate(Routes.chat(chat)) { popUpTo(Routes.CHATS) } })
        }
        composable(
            Routes.NEW,
            arguments = listOf(
                navArgument("code") {
                    type = NavType.StringType
                    nullable = true
                },
            ),
        ) { entry ->
            NewChatScreen(
                onBack = back,
                onOpenChat = { chat -> navigation.navigate(Routes.chat(chat)) { popUpTo(Routes.CHATS) } },
                onMyCode = { navigation.navigate(Routes.MY_CODE) },
                onNewGroup = { navigation.navigate(Routes.NEW_GROUP) },
                incomingCode = entry.arguments?.getString("code"),
            )
        }
        composable(Routes.MY_CODE) { MyCodeScreen(onBack = back) }
        composable(Routes.MEDIA, arguments = listOf(id, navArgument("message") { type = NavType.StringType })) {
            MediaViewerScreen(onBack = back)
        }
        composable(Routes.STARRED) { StarredScreen(onBack = back, onOpen = openChat) }
        composable(Routes.RECORDINGS) { RecordingsScreen(onBack = back) }
        composable(Routes.DEVICES) { DevicesScreen(onBack = back) }
        composable(Routes.CONNECTION) { ConnectionScreen(onBack = back) }
        composable(Routes.SAFETY) { SafetyScreen(onBack = back, onContact = { navigation.navigate(Routes.contact(it)) }) }
    }
}
