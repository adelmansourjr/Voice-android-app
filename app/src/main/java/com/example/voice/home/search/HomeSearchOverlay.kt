package com.example.voice.home.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.* // ktlint-disable no-wildcard-imports
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.* // ktlint-disable no-wildcard-imports
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import com.example.voice.home.model.Memo
import com.example.voice.util.displayHandle

// overlay ui for searching users and posts
// this composable is presented by home when the user opens the search mode
// the overlay handles two modes users and posts and shows recents when query is empty

@Composable
fun HomeSearchOverlay(
    state: HomeSearchUiState,
    onModeChange: (SearchMode) -> Unit,
    onClose: () -> Unit,
    onOpenUser: (SearchUserSummary) -> Unit,
    onOpenPost: (Memo) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        SearchModeToggleRow(
            mode = state.mode,
            onModeChange = onModeChange,
            onClose = onClose,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        )

        when {
            state.loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            state.query.isBlank() -> {
                UserList(
                    title = "Recent searches",
                    users = state.recents,
                    emptyText = "No recent searches",
                    onOpenUser = onOpenUser
                )
            }
            state.mode == SearchMode.USERS -> {
                UserList(
                    title = "Users",
                    users = state.userResults,
                    emptyText = "No users found",
                    onOpenUser = onOpenUser
                )
            }
            else -> {
                MemoList(
                    title = "Posts",
                    memos = state.postResults,
                    emptyText = "No posts found",
                    onOpenPost = onOpenPost
                )
            }
        }
    }
}

@Composable
private fun SearchModeToggleRow(
    mode: SearchMode,
    onModeChange: (SearchMode) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    // a small row of chips that toggles between users and posts search modes
    // keeps interaction simple and accessible for keyboard and touch
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(
                selected = mode == SearchMode.USERS,
                onClick = { onModeChange(SearchMode.USERS) },
                label = { Text("Users") }
            )
            FilterChip(
                selected = mode == SearchMode.POSTS,
                onClick = { onModeChange(SearchMode.POSTS) },
                label = { Text("Posts") }
            )
        }
        IconButton(onClick = onClose) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Close"
            )
        }
    }
}

@Composable
private fun UserList(
    title: String,
    users: List<SearchUserSummary>,
    emptyText: String,
    onOpenUser: (SearchUserSummary) -> Unit
) {
    // a lazy column that renders a title and a list of users or an empty state
    // this is intentionally simple and delegating to UserRow for per item ui
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
        if (users.isEmpty()) {
            item {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        } else {
            items(users, key = { it.uid }) { u ->
                UserRow(user = u, onClick = { onOpenUser(u) })
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }
}

@Composable
private fun UserRow(user: SearchUserSummary, onClick: () -> Unit) {
    // a compact list item showing handle display name and avatar
    // avatar loading uses coil and provides a fallback icon for missing images
    ListItem(
        headlineContent = {
            Text(
                text = displayHandle(user.handle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        supportingContent = {
            val name = user.displayName
            if (!name.isNullOrBlank()) {
                Text(text = name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        leadingContent = {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center
            ) {
                if (!user.avatarUrl.isNullOrBlank()) {
                    SubcomposeAsyncImage(
                        model = user.avatarUrl,
                        contentDescription = "Avatar",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        loading = {
                            Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        },
                        error = {
                            Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                    )
                } else {
                    Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    )
}

@Composable
private fun MemoList(
    title: String,
    memos: List<Memo>,
    emptyText: String,
    onOpenPost: (Memo) -> Unit
) {
    // show recent posts or search results for posts
    // uses MemoRow to show a compact preview and open the full post on click
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
        if (memos.isEmpty()) {
            item {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        } else {
            items(memos, key = { it.id }) { memo ->
                MemoRow(
                    title = memo.title,
                    handle = memo.handle,
                    onClick = { onOpenPost(memo) }
                )
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }
}

@Composable
private fun MemoRow(title: String, handle: String?, onClick: () -> Unit) {
    // memo row styling and click handling
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = displayHandle(handle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
