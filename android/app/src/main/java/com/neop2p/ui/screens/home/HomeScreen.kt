package com.neop2p.ui.screens.home

import androidx.activity.compose.*
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateValueAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.neop2p.NeoP2PConfig
import com.neop2p.R
import com.neop2p.data.local.*
import com.neop2p.data.local.dao.*
import com.neop2p.data.p2p.*
import com.neop2p.data.reputation.ReputationSystem
import com.neop2p.domain.model.OfferStatus
import com.neop2p.domain.model.OfferType
import com.neop2p.domain.model.Peer
import com.neop2p.domain.model.TradeOffer
import com.neop2p.ui.components.NeoEmptyState
import com.neop2p.ui.design.NeoP2PTheme
import com.neop2p.ui.components.ReputationBadge
import com.neop2p.data.reputation.ReputationSystem.PeerReputation
import com.neop2p.ui.design.NeoAvatar
import com.neop2p.ui.design.NeoCard
import com.neop2p.ui.design.NeoFilterChip
import com.neop2p.ui.design.LocalToastState
import com.neop2p.ui.design.NeoToastKind
import com.neop2p.ui.design.NeoFab
import com.neop2p.ui.design.NeoSkeletonCard
import com.neop2p.ui.design.NeoStatusDot
import com.neop2p.ui.design.NeoTheme
import com.neop2p.ui.util.fiatMethodIcon
import com.neop2p.ui.util.formatBtc
import com.neop2p.ui.util.formatDurationShort
import com.neop2p.ui.util.formatIdr
import com.neop2p.ui.util.formatIdrNoCurrency
import com.neop2p.ui.design.buyColor
import com.neop2p.ui.design.sellColor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import javax.inject.Inject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onCreateOffer: () -> Unit,
    onOfferClick: (String) -> Unit,
    onOpenChatHistory: () -> Unit,
    onEscrowClick: (String) -> Unit,
    onNavigate: (com.neop2p.ui.components.AppTab) -> Unit = {},
    onOpenOemNotifications: () -> Unit = {},
    onInvite: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val viewModel: HomeViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val activeEscrow by viewModel.activeEscrow.collectAsStateWithLifecycle()
    val chatUnreadTotal by viewModel.chatUnreadTotal.collectAsStateWithLifecycle()
    val relayConnected by viewModel.relayConnected.collectAsStateWithLifecycle()

    // P0-4: when the identity seed is locked behind device auth (unlock window
    // expired), surface a BiometricPrompt so the user can re-authorize the
    // Keystore key (biometric or PIN). After success we retry the pending op.
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val identityLocked = viewModel.identityLocked.collectAsStateWithLifecycle().value
    LaunchedEffect(identityLocked) {
        if (identityLocked && activity is FragmentActivity) {
            viewModel.consumeIdentityLocked()
            val executor = ContextCompat.getMainExecutor(activity)
            val prompt = BiometricPrompt(
                activity, executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        super.onAuthenticationSucceeded(result)
                        // Re-arm the auth-gated key; retry the pending sync.
                        viewModel.startBackgroundSync()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        super.onAuthenticationError(errorCode, errString)
                        if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                            errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
                        ) {
                            Log.w("HomeScreen", "Unlock prompt failed: $errString")
                        }
                    }
                }
            )
            val promptInfo = BiometricPrompt.PromptInfo.Builder()
                .setTitle(activity.getString(R.string.home_unlock_title))
                .setSubtitle(activity.getString(R.string.home_unlock_subtitle))
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                .build()
            prompt.authenticate(promptInfo)
        }
    }

    // P0-4-2: if the app started while the phone was locked, the P0-4 guard
    // skipped startBackgroundSync() and the transports never came up (relay
    // never learned our peerId → peers get "delivery failed: peer not found").
    // On every resume, retry once if the transport is still inactive.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (!viewModel.isTransportActive()) {
                    Log.w("HomeScreen", "Transport inactive on resume — restarting background sync")
                    viewModel.startBackgroundSync()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Request POST_NOTIFICATIONS on Android 13+ so the P2P foreground service
    // ("Connected to network") can show a notification. Then start that service
    // (declared in the manifest but never started — it was dead code).
    var notifBannerDismissed by remember { mutableStateOf(false) }
    val notifPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* granted or denied — service still runs; user can enable in settings */ }
    fun hasNotifPermission(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    var showNotifRationale by remember { mutableStateOf(false) }
    val notifRationalePrefs = remember {
        context.getSharedPreferences("neop2p_notif_rationale", android.content.Context.MODE_PRIVATE)
    }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            when (notifRationaleDecision(
                hasPermission = hasNotifPermission(),
                rationaleShown = notifRationalePrefs.getBoolean("shown", false)
            )) {
                NotifRationaleDecision.SHOW_RATIONALE -> showNotifRationale = true
                NotifRationaleDecision.REQUEST -> notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                NotifRationaleDecision.NONE -> {}
            }
        }
        val svcIntent = android.content.Intent(context, com.neop2p.service.P2PBackgroundService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(svcIntent)
        } else {
            context.startService(svcIntent)
        }
    }

    NeoP2PTheme {
        val snackbarHostState = remember { SnackbarHostState() }
        val toast = LocalToastState.current
        LaunchedEffect(Unit) {
            viewModel.escrowEvents.collect { t ->
                val text = when (t.status) {
                    "funded" -> context.getString(R.string.home_escrow_funded)
                    "released" -> context.getString(R.string.home_escrow_released)
                    "disputed" -> context.getString(R.string.home_escrow_disputed)
                    "refunded" -> context.getString(R.string.home_escrow_refunded)
                    "cancelled" -> context.getString(R.string.home_escrow_cancelled)
                    else -> return@collect
                }
                // Prefer the shared toast host; the snackbar is the fallback when
                // Home is composed outside the nav host (previews, tests).
                if (toast != null) {
                    toast.show(
                        text = text,
                        kind = NeoToastKind.INFO,
                        actionLabel = context.getString(R.string.general_view),
                        onAction = { onEscrowClick(t.escrowId) }
                    )
                    return@collect
                }
                val result = snackbarHostState.showSnackbar(
                    message = text,
                    actionLabel = context.getString(R.string.general_view),
                    duration = SnackbarDuration.Short
                )
                if (result == SnackbarResult.ActionPerformed) {
                    onEscrowClick(t.escrowId)
                }
            }
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                CenterAlignedTopAppBar(
                    title = { Text(stringResource(R.string.app_name)) },
                    navigationIcon = {
                        // Quick access to the active trade: chat with the matched
                        // peer, or the most recent escrow. Disabled when none.
                        Row {
                            // Always-available chat history: every conversation,
                            // including finished trades. Badge = total unread
                            // across all threads.
                            BadgedBox(
                                badge = {
                                    if (chatUnreadTotal > 0) {
                                        Badge {
                                            Text(if (chatUnreadTotal > 99) "99+" else chatUnreadTotal.toString())
                                        }
                                    }
                                }
                            ) {
                                IconButton(onClick = onOpenChatHistory) {
                                    Icon(
                                        painter = painterResource(id = R.drawable.ic_send),
                                        contentDescription = stringResource(R.string.home_cd_chat)
                                    )
                                }
                            }
                            IconButton(
                                onClick = { activeEscrow?.let(onEscrowClick) },
                                enabled = activeEscrow != null
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_crypto_lock),
                                    contentDescription = stringResource(R.string.home_cd_escrow)
                                )
                            }
                        }
                    },
                    actions = {
                        // Navigation moved to the bottom bar (Market / Wallet /
                        // Trades / Profile); the top bar keeps only contextual
                        // quick access to the active trade (chat + escrow).
                    }
                )
            },
            content = { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    when (val s = state) {
                        is HomeViewModel.UiState.Loading -> LoadingScreen()
                        is HomeViewModel.UiState.Error -> ErrorScreen(
                            message = s.message,
                            onRetry = { viewModel.refresh() }
                        )
                        is HomeViewModel.UiState.Success -> {
                            val data = s.data
                            val portfolio by viewModel.portfolio.collectAsStateWithLifecycle()
                            val transportDown by viewModel.transportDown.collectAsStateWithLifecycle()
                            HomeContent(
                                offers = data.offers,
                                peers = data.peers,
                                reputations = data.reputations,
                                myPeerId = data.myPeerId,
                                isRefreshing = viewModel.isRefreshing.collectAsStateWithLifecycle().value,
                                relayConnected = relayConnected,
                                transportDown = transportDown,
                                onTransportRetry = { viewModel.refresh() },
                                portfolio = portfolio,
                                showNotifBanner = !notifBannerDismissed && !hasNotifPermission(),
                                onNotifBannerDismiss = { notifBannerDismissed = true },
                                onOpenOemNotifications = onOpenOemNotifications,
                                onInvite = onInvite,
                                onCreateOffer = onCreateOffer,
                                onOfferClick = onOfferClick,
                                onRefresh = { viewModel.refresh() },
                                onBlockPeer = { peerId -> viewModel.blockPeer(peerId) },
                                onNavigate = onNavigate
                            )
                        }
                    }
                }
            }
        )
        if (showNotifRationale) {
            AlertDialog(
                onDismissRequest = { showNotifRationale = false },
                title = { Text(stringResource(R.string.notif_rationale_title)) },
                text = { Text(stringResource(R.string.notif_rationale_body)) },
                confirmButton = {
                    TextButton(onClick = {
                        showNotifRationale = false
                        notifRationalePrefs.edit().putBoolean("shown", true).apply()
                        notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }) {
                        Text(stringResource(R.string.notif_rationale_allow))
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showNotifRationale = false
                        notifRationalePrefs.edit().putBoolean("shown", true).apply()
                    }) {
                        Text(stringResource(R.string.notif_rationale_later))
                    }
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoadingScreen(
    modifier: Modifier = Modifier
) {
    // Skeleton feed — the shimmer now lives inside NeoSkeletonCard, which stops
    // at a fixed alpha under reduced motion.

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(color = MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(vertical = 16.dp)
    ) {
        items(5) {
            SkeletonCard()
        }
    }
}

@Composable
private fun SkeletonCard(
    modifier: Modifier = Modifier
) {
    NeoSkeletonCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = NeoTheme.spacing.lg, vertical = NeoTheme.spacing.sm)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ErrorScreen(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) = Box(
    modifier = modifier
        .fillMaxSize()
        .padding(24.dp),
    contentAlignment = Alignment.Center
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_warning),
            contentDescription = stringResource(R.string.general_error),
            modifier = Modifier.size(64.dp)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = message,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground
        )

        Spacer(modifier = Modifier.height(24.dp))

        Button(
            onClick = onRetry,
            modifier = Modifier
                .width(120.dp)
                .height(40.dp)
        ) {
            Text(stringResource(R.string.general_retry))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransportDownBanner(onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.WifiOff, contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.home_transport_down_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer)
                Text(stringResource(R.string.home_transport_down_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer)
            }
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.home_transport_down_retry))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeContent(
    offers: List<TradeOffer>,
    peers: List<Peer>,
    reputations: Map<String, PeerReputation>,
    myPeerId: String,
    isRefreshing: Boolean,
    relayConnected: Boolean,
    transportDown: Boolean = false,
    onTransportRetry: () -> Unit = {},
    portfolio: PortfolioHeader = PortfolioHeader(),
    showNotifBanner: Boolean = false,
    onNotifBannerDismiss: () -> Unit = {},
    onOpenOemNotifications: () -> Unit = {},
    onInvite: () -> Unit = {},
    onCreateOffer: () -> Unit,
    onOfferClick: (String) -> Unit,
    onRefresh: () -> Unit,
    onBlockPeer: (String) -> Unit = {},
    onNavigate: (com.neop2p.ui.components.AppTab) -> Unit = {},
    modifier: Modifier = Modifier
) {
    // Market filter: method chips + min/max IDR. Local-only (filters the
    // already-loaded feed) — no server round-trip.
    var methodFilter by remember { mutableStateOf<String?>(null) }
    var minIdr by remember { mutableStateOf("") }
    var maxIdr by remember { mutableStateOf("") }
    // Sort: newest first / soonest expiry. Local-only, in-hand data.
    var sortMode by remember { mutableStateOf(SortMode.NEWEST) }

    val filtered = remember(offers, methodFilter, minIdr, maxIdr, sortMode) {
        val base = offers.filter { offer ->
            (methodFilter == null || methodFilter in offer.fiatMethods) &&
                (minIdr.isBlank() || offer.fiatAmount >= (minIdr.toLongOrNull() ?: 0L)) &&
                (maxIdr.isBlank() || offer.fiatAmount <= (maxIdr.toLongOrNull() ?: Long.MAX_VALUE))
        }
        when (sortMode) {
            SortMode.NEWEST -> base.sortedByDescending { it.createdAt }
            SortMode.TTL_SHORTEST -> base.sortedBy { it.expiresAt ?: Long.MAX_VALUE }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Transport-down banner: the RNS transport failed to start / is
        // unreachable — surface it so a silent dead feed is never mistaken for
        // "no offers". Retry re-attempts the transport directly.
        if (transportDown) {
            TransportDownBanner(onRetry = onTransportRetry)
        }
        // Portfolio header: open trades + locked + unread — marketplace overview
        // without opening Wallet. Keeps user aware of funds at stake.
        if (portfolio.openTrades > 0 || portfolio.lockedSats > 0L || portfolio.unreadTotal > 0) {
            PortfolioHeaderCard(
                portfolio = portfolio,
                relayConnected = relayConnected,
                onOpenTrades = { onNavigate(com.neop2p.ui.components.AppTab.TRADES) }
            )
        }
        // Notification-denied banner: relay-fed market needs notifications for
        // takes/paid/release events — silent denial = missed trades. Dismissable
        // per session; "Perbaiki" jumps to the per-brand OEM kill guide.
        if (showNotifBanner) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_warning),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.home_notif_denied),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onOpenOemNotifications) {
                        Text(stringResource(R.string.home_notif_fix))
                    }
                    IconButton(onClick = onNotifBannerDismiss) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(R.string.general_close)
                        )
                    }
                }
            }
        }

        // Sync-status banner: relay-fed market, so offline = stale feed.
        if (!relayConnected) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_warning),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.home_offline),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Filter chip row: Semua / per-method + IDR range.
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            NeoFilterChip(
                text = stringResource(R.string.home_filter_all),
                selected = methodFilter == null,
                onClick = { methodFilter = null }
            )
            NeoP2PConfig.FIAT_METHODS.forEach { method ->
                val selected = methodFilter == method.id
                NeoFilterChip(
                    text = method.displayNameId,
                    selected = selected,
                    onClick = { methodFilter = if (selected) null else method.id }
                )
            }
            // Sort toggle: newest / soonest expiry.
            var sortMenuOpen by remember { mutableStateOf(false) }
            Box {
                NeoFilterChip(
                    text = stringResource(
                        when (sortMode) {
                            SortMode.NEWEST -> R.string.home_sort_newest
                            SortMode.TTL_SHORTEST -> R.string.home_sort_ttl
                        }
                    ),
                    selected = false,
                    onClick = { sortMenuOpen = true }
                )
                DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.home_sort_newest)) },
                        onClick = { sortMode = SortMode.NEWEST; sortMenuOpen = false }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.home_sort_ttl)) },
                        onClick = { sortMode = SortMode.TTL_SHORTEST; sortMenuOpen = false }
                    )
                }
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            OutlinedTextField(
                value = minIdr,
                onValueChange = { minIdr = it.filter { c -> c.isDigit() }.take(12) },
                label = { Text(stringResource(R.string.home_filter_min)) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            OutlinedTextField(
                value = maxIdr,
                onValueChange = { maxIdr = it.filter { c -> c.isDigit() }.take(12) },
                label = { Text(stringResource(R.string.home_filter_max)) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        }

        Box(modifier = Modifier.fillMaxSize()) {
            PullToRefreshBox(
                isRefreshing = isRefreshing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize()
            ) {
                // Offer feed
                if (filtered.isEmpty()) {
                    NeoEmptyState(
                        painter = painterResource(id = R.drawable.ic_trending_up),
                        title = stringResource(R.string.home_no_offers),
                        hint = stringResource(R.string.home_no_offers_hint),
                        actions = {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Button(onClick = onCreateOffer) {
                                    Text(stringResource(R.string.home_empty_create_offer))
                                }
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = onInvite) {
                                    Text(stringResource(R.string.home_empty_invite))
                                }
                            }
                        }
                    )
                } else {
                    TradeOfferList(
                        offers = filtered,
                        peers = peers,
                        reputations = reputations,
                        myPeerId = myPeerId,
                        onOfferClick = onOfferClick,
                        onBlockPeer = onBlockPeer
                    )
                }
            }

            // Create Offer FAB (in BoxScope — aligned to bottom-right)
            NeoFab(
                text = stringResource(R.string.home_create_offer),
                icon = painterResource(id = R.drawable.ic_add),
                onClick = onCreateOffer,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(NeoTheme.spacing.lg)
            )
        } // Box
    } // Column
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TradeOfferList(
    offers: List<TradeOffer>,
    peers: List<Peer>,
    reputations: Map<String, PeerReputation>,
    myPeerId: String,
    onOfferClick: (String) -> Unit,
    onBlockPeer: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val peerMap = peers.associateBy { it.peerId }

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
    ) {
        itemsIndexed(items = offers, key = { _, offer -> offer.offerId }) { index, offer ->
            Box(Modifier.animateItem()) {
                TradeOfferCard(
                    offer = offer,
                    peer = peerMap[offer.creatorPeerId],
                    reputation = reputations[offer.creatorPeerId],
                    visuals = offerCardVisuals(offer, myPeerId, System.currentTimeMillis()),
                    onClick = { onOfferClick(offer.offerId) },
                    onBlockPeer = onBlockPeer
                )
            }

            if (index < offers.size - 1) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    thickness = 1.dp
                )
            }
        }
    }
}

@Composable
private fun PortfolioHeaderCard(
    portfolio: PortfolioHeader,
    relayConnected: Boolean,
    onOpenTrades: () -> Unit
) {
    val stats = bentoStats(portfolio)
    NeoCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = NeoTheme.spacing.lg, vertical = NeoTheme.spacing.sm),
        onClick = onOpenTrades
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (stats.isEmpty()) {
                Text(
                    text = stringResource(R.string.home_portfolio_open, 0),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            } else {
                stats.forEachIndexed { index, stat ->
                    if (index > 0) Spacer(Modifier.width(NeoTheme.spacing.xl))
                    Column {
                        Text(
                            text = statLabel(stat.label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stat.value,
                            style = if (stat.label == "open" || stat.label == "unread") {
                                NeoTheme.type.moneyMedium
                            } else {
                                NeoTheme.type.moneySmall
                            },
                            color = if (stat.accent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            ConnectionDot(relayConnected)
        }
    }
}

@Composable
private fun statLabel(key: String): String = when (key) {
    "unread" -> stringResource(R.string.home_unread_label)
    "locked" -> stringResource(R.string.home_locked_label)
    else -> stringResource(R.string.home_open_label)
}

@Composable
private fun ConnectionDot(connected: Boolean) {
    val family = if (connected) {
        NeoTheme.colors.status.confirmed
    } else {
        NeoTheme.colors.status.actionRequired
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        NeoStatusDot(family, pulse = !connected)
        Spacer(Modifier.width(NeoTheme.spacing.xs))
        Text(
            text = if (connected) {
                stringResource(R.string.home_connected)
            } else {
                stringResource(R.string.home_syncing)
            },
            style = MaterialTheme.typography.labelSmall,
            color = family.content
        )
    }
}

/** Offer feed sort modes (HomeContent). */
private enum class SortMode { NEWEST, TTL_SHORTEST }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TradeOfferCard(
    offer: TradeOffer,
    peer: Peer?,
    reputation: PeerReputation?,
    visuals: OfferCardVisuals,
    onClick: () -> Unit,
    onBlockPeer: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isBuy = offer.type == OfferType.BUY
    val isLocked = visuals.isLocked
    val accentColor = if (isBuy) MaterialTheme.colorScheme.buyColor else MaterialTheme.colorScheme.sellColor
    val lockedClosed = isLocked && !visuals.canOpen
    val showBlockDialog = remember { mutableStateOf(false) }

    if (showBlockDialog.value) {
        AlertDialog(
            onDismissRequest = { showBlockDialog.value = false },
            title = { Text(stringResource(R.string.peer_block_confirm_title)) },
            text = { Text(stringResource(R.string.peer_block_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showBlockDialog.value = false
                    onBlockPeer(offer.creatorPeerId)
                }) {
                    Text(stringResource(R.string.peer_blocked))
                }
            },
            dismissButton = {
                TextButton(onClick = { showBlockDialog.value = false }) {
                    Text(stringResource(R.string.general_cancel))
                }
            }
        )
    }

    NeoCard(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (lockedClosed) 0.7f else 1f)
            .padding(horizontal = NeoTheme.spacing.lg, vertical = NeoTheme.spacing.sm),
        onClick = if (visuals.canOpen) onClick else null
    ) {
            // Header row: peer identity (left) + status/action (right).
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Peer avatar/nickname
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        NeoAvatar(
                            peerId = offer.creatorPeerId,
                            label = peer?.nickname ?: stringResource(R.string.general_anonymous),
                            size = 36.dp
                        )
                        Spacer(Modifier.width(NeoTheme.spacing.md))
                        Column {
                            Text(
                                text = peer?.nickname
                                    ?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.general_anonymous),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (visuals.isOwn) {
                                Spacer(Modifier.height(NeoTheme.spacing.xxs))
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Text(
                                        text = stringResource(R.string.home_offer_mine),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(NeoTheme.spacing.xxs))
                            ReputationBadge(reputation = reputation)
                        }
                    }
                }

                // Action column: Locked badge / expiry + View Details.
                Column(horizontalAlignment = Alignment.End) {
                    if (isLocked) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_lock),
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.home_offer_locked),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    maxLines = 1
                                )
                            }
                        }
                        // Authorized parties (seller / buyer) can still open
                        // a locked offer — show the affordance under the badge.
                        if (visuals.canOpen) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.home_view_details),
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor
                            )
                        }
                    } else {
                        // Expiry badge: stale offers stay visible-but-blocked
                        // (BasicSwap "offer valid" pattern) — the countdown shows
                        // under 1h, "Kedaluwarsa" when past the TTL.
                        if (visuals.isExpired) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.offer_expired),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1
                            )
                        } else if (visuals.expiringSoon) {
                            val expiresAt = offer.expiresAt
                            if (expiresAt != null) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(
                                        R.string.offer_expires_in,
                                        formatDurationShort(
                                            (expiresAt - System.currentTimeMillis()).coerceAtLeast(0L)
                                        )
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 1
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.home_view_details),
                            style = MaterialTheme.typography.labelMedium,
                            color = accentColor
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                // Block trader — local-only, hides this peer's offers from the feed.
                IconButton(
                    onClick = { showBlockDialog.value = true }
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_block),
                        contentDescription = stringResource(R.string.peer_block),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // Money block — full card width, so the amount never truncates
            // and the rate line never wraps.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(
                        if (isBuy) R.drawable.ic_trending_down else R.drawable.ic_trending_up
                    ),
                    contentDescription = if (isBuy) stringResource(R.string.trade_buy) else stringResource(R.string.trade_sell),
                    modifier = Modifier.size(20.dp),
                    tint = accentColor
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.common_btc_amount, formatBtc(offer.cryptoAmountSats)),
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = NeoTheme.type.mono.fontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Money hero — tabular figures + display scale + animated color + count-up.
            val fiatColor by animateColorAsState(
                targetValue = if (isBuy) MaterialTheme.colorScheme.buyColor else MaterialTheme.colorScheme.sellColor,
                label = "fiatAmountColor"
            )
            val LongToVector: TwoWayConverter<Long, AnimationVector1D> = TwoWayConverter(
                { AnimationVector1D(it.toFloat()) },
                { it.value.toLong() }
            )
            val animatedFiat by animateValueAsState(
                targetValue = offer.fiatAmount,
                typeConverter = LongToVector,
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                label = "fiatCountUp"
            )
            Text(
                text = stringResource(R.string.home_fiat_amount, formatIdr(animatedFiat)),
                style = MaterialTheme.typography.titleLarge
                    .copy(fontFeatureSettings = "tnum"),
                fontFamily = NeoTheme.type.mono.fontFamily,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = fiatColor
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.home_at_price),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.home_price_per_btc, formatIdrNoCurrency(offer.pricePerUnit)),
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = NeoTheme.type.mono.fontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    painter = painterResource(id = R.drawable.ic_info_outline),
                    contentDescription = stringResource(R.string.home_cd_price_info),
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    val firstMethod = offer.fiatMethods.firstOrNull()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            painter = painterResource(id = fiatMethodIcon(firstMethod)),
                            contentDescription = stringResource(R.string.home_cd_fiat_method),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = firstMethod ?: stringResource(R.string.home_bank),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.home_methods, offer.fiatMethods.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
    }
}

// ─── ViewModel ───────────────────────────────────────────────
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val identityManager: IdentityManager,
    private val orchestrator: P2POrchestrator,
    private val reputationSystem: ReputationSystem,
    private val offerDao: OfferDao,
    private val peerDao: PeerDao,
    private val escrowDao: EscrowDao,
    private val escrowService: com.neop2p.data.escrow.EscrowService,
    private val blockedPeerStore: com.neop2p.data.local.BlockedPeerStore,
    private val chatMessageDao: ChatMessageDao
) : androidx.lifecycle.ViewModel() {

    private val _uiState = MutableStateFlow<UiState>(UiState.Loading)
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    // Total unread across every conversation (top-bar chat icon badge). The
    // icon opens the full Chats list, so the badge is not scoped to one trade.
    private val _chatUnreadTotal = MutableStateFlow(0)
    val chatUnreadTotal: StateFlow<Int> = _chatUnreadTotal.asStateFlow()

    // Portfolio header: open trades count + locked sats (seller deposits).
    // Derived from escrowDao + chat unread so the marketplace gives a
    // wallet-like overview without opening Wallet.
    private val _portfolio = MutableStateFlow(PortfolioHeader())
    val portfolio: StateFlow<PortfolioHeader> = _portfolio.asStateFlow()

    // RNS transport connectivity for the sync banner: derived from the
    // orchestrator's transport-ready signal (the feed is RNS-fed).
    val relayConnected: StateFlow<Boolean> = orchestrator.transportReady

    // Foreground escrow transitions (funded / released / disputed / refunded /
    // cancelled) surfaced as in-app snackbars — the notification dispatcher
    // suppresses these while the app is foregrounded, so the home screen is the
    // user's live view of trade-critical changes.
    private val _escrowEvents = MutableSharedFlow<com.neop2p.data.escrow.EscrowService.EscrowTransition>(replay = 0)
    val escrowEvents: SharedFlow<com.neop2p.data.escrow.EscrowService.EscrowTransition> = _escrowEvents.asSharedFlow()

    init {
        viewModelScope.launch {
            escrowService.transitions.collect { t ->
                if (t.status in setOf("funded", "released", "disputed", "refunded", "cancelled")) {
                    _escrowEvents.emit(t)
                }
            }
        }
    }

    // Quick-access target for the top bar: the most recent escrow.
    private val _activeEscrow = MutableStateFlow<String?>(null)
    val activeEscrow: StateFlow<String?> = _activeEscrow.asStateFlow()

    // P0-4: set when the identity seed is gated behind device auth (unlock window
    // expired) and a BiometricPrompt is needed to re-arm the Keystore key.
    private val _identityLocked = MutableStateFlow(false)
    val identityLocked: StateFlow<Boolean> = _identityLocked.asStateFlow()

    // Inverted from the orchestrator's transport-ready signal: true while the
    // RNS transport is down, so Home can show the offline banner.
    val transportDown: StateFlow<Boolean> = orchestrator.transportReady.map { !it }.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false
    )

    // Bumped on every block/unblock so the offer-feed combine re-runs and the
    // blocked peer's offers leave the list immediately (SharedPreferences has
    // no observable flow — this is the recomposition trigger).
    private val _blocklistVersion = MutableStateFlow(0L)

    fun consumeIdentityLocked() {
        _identityLocked.value = false
    }

    /** True if the RNS transport is currently running. */
    fun isTransportActive(): Boolean = orchestrator.isRunning()

    /** Block a peer locally — their offers leave the feed immediately. */
    fun blockPeer(peerId: String) {
        if (peerId.isBlank()) return
        blockedPeerStore.block(peerId)
        _blocklistVersion.update { it + 1 }
    }

    /** Unblock a peer (their offers re-enter on the next relay ingest). */
    fun unblockPeer(peerId: String) {
        blockedPeerStore.unblock(peerId)
        _blocklistVersion.update { it + 1 }
    }

    fun blockedPeers(): List<String> = blockedPeerStore.blockedPeerIds()

    sealed class UiState {
        object Loading : UiState()
        data class Error(val message: String) : UiState()
        data class Success(val data: HomeData) : UiState()
    }

    data class HomeData(
        val offers: List<TradeOffer>,
        val peers: List<Peer>,
        // Identity context for the locked-offer gate: only the offer creator
        // (seller) and the matched peer (buyer) may
        // open a LOCKED offer's details.
        val myPeerId: String = "",
        /** Reputation per seller peerId — the badge needs the profile, not a score. */
        val reputations: Map<String, PeerReputation> = emptyMap()
    )

    init {
        observeDbOffers()
        startBackgroundSync()
        observeActiveTargets()
        observePortfolio()
    }

    private fun observePortfolio() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                escrowDao.getAllEscrows(),
                chatMessageDao.observeAllMessages()
            ) { escrows, messages -> escrows to messages }
                .collect { (escrows, messages) ->
                    val myId = runCatching {
                        identityManager.getOrCreateIdentity().peerId
                    }.getOrDefault("")
                    // Every chip of the header comes from the same pair of
                    // flows, so a chat read-flag update recomputes it too —
                    // the count can no longer outlive the conversation.
                    _portfolio.value = portfolioSummary(escrows, messages, myId)
                    // Top-bar icon badge: unread across ALL threads (the Chats
                    // list, not just escrow-linked ones).
                    _chatUnreadTotal.value = ChatUnreadPolicy.unreadTotal(messages, myId)
                }
        }
    }

    /**
     * Derive the top-bar quick-access target from the DB: the most recent
     * escrow id.
     *
     * The chat shortcut is gone: the top-bar chat icon opens the full Chats
     * list ([ChatHistoryScreen]) instead of jumping to the one active trade.
     */
    private fun observeActiveTargets() {
        viewModelScope.launch(Dispatchers.IO) {
            escrowDao.getAllEscrows().collect { escrows ->
                _activeEscrow.value = escrows
                    .sortedByDescending { it.created_at }
                    .firstOrNull { it.status != "CANCELLED" }
                    ?.escrow_id
            }
        }
    }

    private fun observeDbOffers() {
        viewModelScope.launch(Dispatchers.Main) {
            combine(
                offerDao.getAllOffers()
                    .map { entities -> entities.map { it.toDomain() } },
                peerDao.getAllPeers()
                    .map { entities -> entities.map { it.toDomain() } },
                _blocklistVersion
            ) { offers, peers, _ ->
                // Terminal trades (COMPLETED/CANCELLED) leave the marketplace
                // feed — a finished escrow's offer must not keep listing.
                // EscrowService marks the offer terminal on release/refund and
                // syncs it via LXMF offer_status, so both devices converge.
                // PAUSED offers (seller soft-lock) also leave the public feed,
                // BUT the creator keeps seeing their own so they can
                // re-activate (T9 — pause/re-activate flow).
                val myIdFeed = runCatching {
                    identityManager.getOrCreateIdentity().peerId
                }.getOrDefault("")
                val live = offers.filter {
                    it.status != OfferStatus.COMPLETED &&
                        it.status != OfferStatus.CANCELLED &&
                        (it.status != OfferStatus.PAUSED || it.creatorPeerId == myIdFeed) &&
                        !blockedPeerStore.isBlocked(it.creatorPeerId)
                }
                // Reputation ranking (post-trade only): higher-rep sellers first.
                // TradeOffer has no sellerPeerId — in this sell-only app the
                // offer creator IS the seller.
                val ranked = live.sortedByDescending {
                    reputationSystem.getReputation(it.creatorPeerId).score
                }
                val myId = myIdFeed
                val reputations = ranked.associate {
                    it.creatorPeerId to reputationSystem.getReputation(it.creatorPeerId)
                }
                HomeData(ranked, peers, myId, reputations)
            }.catch { e ->
                emit(HomeData(emptyList(), emptyList()))
                _uiState.value = UiState.Error("DB error: ${e.message}")
            }.collect { data ->
                _uiState.value = UiState.Success(data)
            }
        }
    }

    fun startBackgroundSync() {
        // P0-4-2: if the app started while the identity was locked (phone
        // locked at boot), the transport never came up and peers' messages
        // then fail with "delivery failed: peer not found". Guard with
        // isActive() so the resume path below can bring the transport up
        // once the identity is unlocked.
        if (orchestrator.isRunning()) {
            Log.d("HomeViewModel", "Transport already active — skipping duplicate start")
            return
        }
        val myPubkey = try {
            identityManager.getOrCreateIdentity().nostrPubkeyHex
        } catch (e: IdentityLockedException) {
            // P0-4: identity gated behind device auth (unlock window expired).
            // Surface the unlock prompt so the user can re-arm the key, then
            // this method is retried from onAuthenticationSucceeded.
            _identityLocked.value = true
            Log.w("HomeViewModel", "Identity locked; prompting unlock: ${e.message}")
            return
        } catch (e: Exception) {
            // Unexpected identity failure — skip connecting until a refresh.
            Log.w("HomeViewModel", "Identity not available for sync: ${e.message}")
            return
        }
        viewModelScope.launch {
            // The orchestrator dispatches ALL inbound P2P messages (pre-key
            // handshake, chat, offer relay) and starts the transport — it must
            // be running or peers' handshakes and messages are silently
            // dropped. It is idempotent, so the identity-unlock retry path can
            // call this again safely. MUST run off the main thread: RNS/LXMF
            // init (Identity.fromPublicKey → toHexString) is slow enough to
            // ANR the main looper (seen on Pixel 8, 2026-09-04).
            withContext(Dispatchers.IO) {
                orchestrator.start().onFailure {
                    android.util.Log.w("HomeViewModel", "P2P orchestrator start failed: ${it.message}")
                }
            }
        }
    }

    fun refresh() {
        if (_isRefreshing.value) return
        _isRefreshing.value = true
        viewModelScope.launch {
            try {
                // Pull-to-refresh: re-announce our own open offers NOW (peers
                // re-fetch them) and re-request any digest we saw but never
                // fetched. The orchestrator is idempotent — start() only brings
                // the transport up if it is down (identity-lock retry), and
                // retryTransport() bypasses the running short-circuit so a
                // dead-node start actually re-attempts.
                withContext(Dispatchers.IO) {
                    orchestrator.start()
                    if (!orchestrator.transportReady.value) {
                        orchestrator.retryTransport()
                    }
                    orchestrator.refreshFeed()
                }
            } catch (e: IdentityLockedException) {
                // P0-4: unlock window expired — surface the unlock prompt and retry.
                _identityLocked.value = true
                Log.w("HomeViewModel", "Identity locked on refresh; prompting unlock: ${e.message}")
            } catch (e: Exception) {
                Log.w("HomeViewModel", "Refresh failed: ${e.message}")
            } finally {
                _isRefreshing.value = false
            }
        }
    }
}
