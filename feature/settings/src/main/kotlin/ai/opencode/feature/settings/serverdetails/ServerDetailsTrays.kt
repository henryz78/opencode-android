package ai.opencode.feature.settings.serverdetails

import ai.opencode.core.R as CoreR
import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.serverconfig.ConfigDocument
import ai.opencode.feature.settings.serverconfig.ServerConfigFeature
import ai.opencode.server.model.OpenCodeIntegration
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSheetHandle
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.motion.Motion
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.PageTransitions
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.server.model.OpenCodeAccount
import ai.opencode.server.model.OpenCodeAutocompleteSkill
import ai.opencode.server.model.OpenCodeMCPServer
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.ui.unit.IntSize
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import ai.opencode.core.ui.OpenCodeFonts
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * The sheet a Server Details tile or banner opens, one job per tray. Skills and Agents open full
 * height; the rest at half height first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerDetailsTray(
    state: ServerDetailsFeature.State,
    tray: ServerDetailsFeature.Tray,
    send: (ServerDetailsFeature.Action) -> Unit,
    config: ConfigEditing,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = tray.isFullHeight)
    val scope = rememberCoroutineScope()
    val close: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion { send(ServerDetailsFeature.Action.TrayChanged(null)) }
    }
    ModalBottomSheet(
        onDismissRequest = { send(ServerDetailsFeature.Action.TrayChanged(null)) },
        sheetState = sheetState,
        containerColor = OpenCodeTheme.colors.groupedCanvas,
        dragHandle = { OpenCodeSheetHandle() },
        shape = OpenCodeShape.sheetTop,
    ) {
        when (tray) {
            ServerDetailsFeature.Tray.Mcp -> MCPServersTray(state, send, close, config)
            ServerDetailsFeature.Tray.Accounts, ServerDetailsFeature.Tray.AddAccount -> AccountsPages(state, tray == ServerDetailsFeature.Tray.AddAccount, send, close)
            ServerDetailsFeature.Tray.Skills -> SkillsTray(state.capabilities?.skills ?: emptyList(), close, config)
            ServerDetailsFeature.Tray.Agents -> AgentsTray(config, close)
            is ServerDetailsFeature.Tray.Server -> MCPServerTray(state, tray.name, send, close, onBack = null, config = config)
        }
    }
}

/** The config side of Server Details as the trays use it: what the phone's own server can change, and how to open its editor. */
internal class ConfigEditing(val state: ServerConfigFeature.State?, val edit: (ServerConfigFeature.Action) -> Unit) {
    val editable: Boolean get() = state?.editable == true
}

/** A tray's add button for the phone's own server. */
@Composable
private fun TrayAddButton(title: String, onClick: () -> Unit) {
    OpenCodeSecondaryButton(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        OpenCodeIcon(SFSymbol.Plus, contentDescription = null, size = 18.dp)
        Spacer(Modifier.width(6.dp))
        Text(title)
    }
}

/** The tray's inline title bar: Back inside the MCP list, the title and subtitle, Close. */
@Composable
private fun TrayHeader(title: String?, subtitle: String?, onClose: () -> Unit, onBack: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(48.dp)) {
            if (onBack != null) {
                OpenCodeIconButton(SFSymbol.ChevronBackward, contentDescription = stringResource(CoreR.string.common_back), onClick = onBack, style = OpenCodeIconButtonStyle.Standard)
            }
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            if (title != null) Text(title, style = OpenCodeTextStyles.headline, color = OpenCodeTheme.colors.text, maxLines = 1)
            if (subtitle != null) {
                Text(subtitle, style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.secondaryText, maxLines = 1)
            }
        }
        Box(Modifier.width(48.dp)) {
            OpenCodeIconButton(SFSymbol.Xmark, contentDescription = stringResource(CoreR.string.common_close), onClick = onClose, style = OpenCodeIconButtonStyle.Standard)
        }
    }
}

/** The inset-grouped card a tray's rows sit on. */
@Composable
private fun TrayCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.padding(horizontal = OpenCodeRadius.card).fillMaxWidth().clip(RoundedCornerShape(OpenCodeRadius.panel)).background(OpenCodeTheme.colors.groupedCard)) {
        content()
    }
}

// MCP servers

@Composable
private fun MCPServersTray(
    state: ServerDetailsFeature.State,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
    config: ConfigEditing,
) {
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = detail != null) { detail = null }
    val reduceMotion = rememberReduceMotion()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val slidePx = with(LocalDensity.current) { PageTransitions.SlideDistance.roundToPx() }
    // The server's page comes and goes on Material's shared axis, as Settings' pages do.
    AnimatedContent(
        targetState = detail,
        transitionSpec = {
            val pushing = targetState != null
            if (pushing) {
                PageTransitions.forward(slidePx, rtl, reduceMotion)
            } else {
                PageTransitions.backward(slidePx, rtl, reduceMotion)
            }.using(
                // The sheet keeps its height through the move: it grows at once for a taller page
                // and shrinks only once the move is done.
                SizeTransform(clip = true) { initial, target ->
                    if (target.height >= initial.height) snap() else snap(delayMillis = Motion.millis(PageTransitions.DURATION_SECONDS))
                },
            )
        },
        label = "mcp-tray-push",
    ) { name ->
        // Each page is opaque and reaches to the sheet's bottom, as a NavigationStack page fills
        // its detent: the page beneath never shows through or below it. The sheet's clip
        // (SizeTransform) bounds the paint.
        val canvas = OpenCodeTheme.colors.groupedCanvas
        Box(
            Modifier
                .fillMaxWidth()
                .drawBehind { drawRect(canvas, size = Size(size.width, size.height + PageUnderpaint.toPx())) },
        ) {
            if (name != null) {
                MCPServerTray(state, name, send, close, onBack = { detail = null }, config = config)
            } else {
                MCPServersList(state, send, close, config) { detail = it }
            }
        }
    }
}

/** Accounts and Add Account, pushed and popped on the same shared axis as the MCP server's page. */
@Composable
private fun AccountsPages(
    state: ServerDetailsFeature.State,
    adding: Boolean,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
) {
    BackHandler(enabled = adding) { send(ServerDetailsFeature.Action.TrayChanged(ServerDetailsFeature.Tray.Accounts)) }
    val reduceMotion = rememberReduceMotion()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val slidePx = with(LocalDensity.current) { PageTransitions.SlideDistance.roundToPx() }
    AnimatedContent(
        targetState = adding,
        transitionSpec = {
            if (targetState) {
                PageTransitions.forward(slidePx, rtl, reduceMotion)
            } else {
                PageTransitions.backward(slidePx, rtl, reduceMotion)
            }.using(
                // Add Account fills the sheet at once; back on Accounts the sheet slides down to it rather than jumping.
                SizeTransform(clip = true) { initial, target ->
                    if (target.height >= initial.height) snap() else MotionRole.Layout.animation(reduceMotion = reduceMotion, visibilityThreshold = IntSize.VisibilityThreshold)
                },
            )
        },
        label = "accounts-tray-push",
    ) { isAdding ->
        val canvas = OpenCodeTheme.colors.groupedCanvas
        Box(
            Modifier
                .fillMaxWidth()
                .drawBehind { drawRect(canvas, size = Size(size.width, size.height + PageUnderpaint.toPx())) },
        ) {
            if (isAdding) AddAccountTray(state, send, close) else AccountsTray(state, send, close)
        }
    }
}

/** How far below its content a tray page paints its canvas (more than any sheet is tall). */
private val PageUnderpaint = 2000.dp

@Composable
private fun MCPServersList(
    state: ServerDetailsFeature.State,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
    config: ConfigEditing,
    open: (String) -> Unit,
) {
    val servers = state.mcpServers
    val connected = servers.count { it.status == OpenCodeMCPServer.Status.Connected }
    val reduceMotion = rememberReduceMotion()
    Column(Modifier.fillMaxWidth()) {
        TrayHeader(stringResource(R.string.settings_server_details_mcp_servers), stringResource(R.string.settings_server_details_mcp_connected_count, connected, servers.size), close)
        LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            itemsIndexed(servers, key = { _, mcp -> mcp.name }) { index, mcp ->
                val shape = when {
                    servers.size == 1 -> RoundedCornerShape(OpenCodeRadius.panel)
                    index == 0 -> RoundedCornerShape(topStart = OpenCodeRadius.panel, topEnd = OpenCodeRadius.panel)
                    index == servers.lastIndex -> RoundedCornerShape(bottomStart = OpenCodeRadius.panel, bottomEnd = OpenCodeRadius.panel)
                    else -> RoundedCornerShape(0.dp)
                }
                Column(Modifier.animateItem(MotionRole.Layout.animation(reduceMotion = reduceMotion), MotionRole.Layout.animation(reduceMotion = reduceMotion, visibilityThreshold = IntOffset.VisibilityThreshold), MotionRole.Layout.animation(reduceMotion = reduceMotion)).padding(horizontal = 16.dp).clip(shape).background(OpenCodeTheme.colors.groupedCard)) {
                    MCPServerRow(
                        mcp = mcp,
                        onOpen = { open(mcp.name) },
                        action = { ServerDetailsFeature.Action.primaryAction(mcp)?.let(send) },
                    )
                    if (index != servers.lastIndex) SettingsDivider(inset = true)
                }
            }
            if (config.editable) {
                item(key = "add") {
                    Box(Modifier.padding(top = 12.dp)) {
                        TrayAddButton(stringResource(R.string.settings_server_config_add_mcp)) { config.edit(ServerConfigFeature.Action.MCPTapped(null)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MCPServerRow(mcp: OpenCodeMCPServer, onOpen: () -> Unit, action: () -> Unit) {
    val brand = ServerBrand.mcp(mcp.name)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusRingTile(brand, mcp.status)
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(brand.name, style = SettingsText.title.copy(fontWeight = FontWeight.SemiBold), color = OpenCodeTheme.colors.text)
            Text(mcp.status.title, style = OpenCodeTextStyles.subheadline, color = mcp.status.tintColor())
        }
        if (mcp.status == OpenCodeMCPServer.Status.Pending) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        } else {
            CapsuleAction(actionTitle(mcp.status), actionKind(mcp.status), action)
        }
    }
}

internal fun actionTitle(status: OpenCodeMCPServer.Status): String = when (status) {
    is OpenCodeMCPServer.Status.NeedsAuth -> localized(R.string.settings_server_details_sign_in)
    is OpenCodeMCPServer.Status.Failed -> localized(CoreR.string.common_retry)
    OpenCodeMCPServer.Status.Connected -> localized(R.string.settings_server_details_disconnect)
    else -> localized(R.string.settings_server_details_connect)
}

internal fun actionKind(status: OpenCodeMCPServer.Status): CapsuleKind = when (status) {
    is OpenCodeMCPServer.Status.NeedsAuth -> CapsuleKind.Prominent
    is OpenCodeMCPServer.Status.Failed -> CapsuleKind.Inverse
    OpenCodeMCPServer.Status.Connected -> CapsuleKind.Neutral
    else -> CapsuleKind.Tinted
}

/** One MCP server: its status, the full error when it failed, and one action. */
@Composable
private fun MCPServerTray(
    state: ServerDetailsFeature.State,
    name: String,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
    onBack: (() -> Unit)?,
    config: ConfigEditing,
) {
    val mcp = state.mcpServers.firstOrNull { it.name == name }
    Column(Modifier.fillMaxWidth()) {
        TrayHeader(null, null, close, onBack)
        if (mcp == null) {
            OpenCodeContentUnavailable(SFSymbol.ServerRack, stringResource(R.string.settings_server_details_server_removed), Modifier.fillMaxWidth().padding(vertical = 16.dp))
            return@Column
        }
        val brand = ServerBrand.mcp(mcp.name)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(
                Modifier.semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusRingTile(brand, mcp.status, size = 48.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(brand.name, style = OpenCodeTextStyles.title2.copy(fontWeight = FontWeight.Bold), color = OpenCodeTheme.colors.text)
                    Text(
                        mcp.status.title,
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                        color = mcp.status.tintColor(),
                    )
                }
            }

            when (mcp.status) {
                is OpenCodeMCPServer.Status.Failed -> mcp.errorText?.let { error ->
                    val red = SettingsTint.Red.color()
                    val shape = RoundedCornerShape(OpenCodeRadius.card)
                    SelectionContainer(
                        Modifier.fillMaxWidth().background(red.copy(alpha = 0.1f), shape).border(0.5.dp, red.copy(alpha = 0.25f), shape).padding(14.dp),
                    ) {
                        Text(
                            error,
                            style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace),
                            color = OpenCodeTheme.colors.text,
                        )
                    }
                }
                is OpenCodeMCPServer.Status.NeedsAuth -> Text(
                    // Android opens the default browser.
                    stringResource(R.string.settings_server_details_needs_sign_in_body, brand.name),
                    style = SettingsText.title,
                    color = OpenCodeTheme.colors.secondaryText,
                )
                else -> Unit
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_server_details_config_name), style = OpenCodeTextStyles.subheadline, color = OpenCodeTheme.colors.secondaryText)
                Spacer(Modifier.weight(1f))
                Text(
                    mcp.name,
                    style = OpenCodeTextStyles.subheadline.copy(fontFamily = OpenCodeFonts.monospace),
                    color = OpenCodeTheme.colors.secondaryText,
                )
            }

            when (mcp.status) {
                OpenCodeMCPServer.Status.Pending -> OpenCodeSecondaryButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_server_details_connecting))
                }
                OpenCodeMCPServer.Status.Connected -> OpenCodeSecondaryButton(
                    stringResource(R.string.settings_server_details_disconnect),
                    onClick = { send(ServerDetailsFeature.Action.DisconnectTapped(mcp.name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                else -> OpenCodePrimaryButton(
                    actionTitle(mcp.status),
                    onClick = { ServerDetailsFeature.Action.primaryAction(mcp)?.let(send) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (config.editable && config.state?.mcpServers?.containsKey(mcp.name) == true) {
                OpenCodeSecondaryButton(
                    stringResource(R.string.settings_server_config_edit),
                    onClick = { config.edit(ServerConfigFeature.Action.MCPTapped(mcp.name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// Accounts

@Composable
private fun AccountsTray(state: ServerDetailsFeature.State, send: (ServerDetailsFeature.Action) -> Unit, close: () -> Unit) {
    val accounts = state.capabilities?.accounts ?: emptyList()
    Column(Modifier.fillMaxWidth()) {
        TrayHeader(stringResource(R.string.settings_server_details_accounts), stringResource(R.string.settings_server_details_accounts_subtitle), close)
        LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            state.accountError?.let { error ->
                item(key = "error") {
                    Text(error, Modifier.padding(horizontal = 20.dp), style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.destructive)
                }
            }
            if (accounts.isEmpty()) {
                item(key = "empty") {
                    OpenCodeContentUnavailable(SFSymbol.PersonCropCircle, stringResource(R.string.settings_server_details_no_accounts), Modifier.fillMaxWidth())
                }
            } else {
                item(key = "accounts") {
                    TrayCard {
                        Column {
                            accounts.forEachIndexed { index, account ->
                                AccountRow(account, onRemove = account.credentialID?.let { { send(ServerDetailsFeature.Action.RemoveTapped(account)) } })
                                if (index != accounts.lastIndex) SettingsDivider(inset = true)
                            }
                        }
                    }
                }
            }
            item(key = "add") {
                OpenCodePrimaryButton(
                    stringResource(R.string.settings_server_details_add_account),
                    onClick = { send(ServerDetailsFeature.Action.AddAccountTapped) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun AccountRow(account: OpenCodeAccount, onRemove: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = if (onRemove != null) 4.dp else 16.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BrandTile(ServerBrand.account(account), size = 36.dp, round = true)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(account.provider, style = SettingsText.title.copy(fontWeight = FontWeight.SemiBold), color = OpenCodeTheme.colors.text)
                account.subtitle?.let {
                    Text(it, style = OpenCodeTextStyles.subheadline, color = OpenCodeTheme.colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(
                account.methodTitle,
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                color = OpenCodeTheme.colors.secondaryText,
                modifier = Modifier.background(tertiarySystemFill(), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        if (onRemove != null) {
            OpenCodeIconButton(
                SFSymbol.Trash,
                contentDescription = stringResource(R.string.settings_server_details_remove_account, account.provider),
                onClick = onRemove,
                style = OpenCodeIconButtonStyle.Standard,
            )
        }
    }
}

/** Accounts › Add Account: every provider the server can connect, searchable; a provider with several methods lists them under it. */
@Composable
private fun AddAccountTray(state: ServerDetailsFeature.State, send: (ServerDetailsFeature.Action) -> Unit, close: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    val integrations = state.integrations
    val shown = integrations?.let { all ->
        if (query.isEmpty()) all else all.filter { it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true) }
    }
    Column(Modifier.fillMaxSize()) {
        TrayHeader(
            stringResource(R.string.settings_server_details_add_account),
            stringResource(R.string.settings_server_details_providers_subtitle),
            close,
            onBack = { send(ServerDetailsFeature.Action.TrayChanged(ServerDetailsFeature.Tray.Accounts)) },
        )
        OpenCodeSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.settings_server_details_search_providers),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        state.accountError?.let { error ->
            Text(error, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.destructive)
        }
        when {
            shown == null && state.integrationsError != null -> OpenCodeContentUnavailable(
                symbol = SFSymbol.ExclamationmarkTriangle,
                title = stringResource(R.string.settings_server_details_providers_failed),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                description = state.integrationsError,
                action = stringResource(CoreR.string.common_try_again),
                onAction = { send(ServerDetailsFeature.Action.AddAccountTapped) },
            )
            shown == null -> Box(Modifier.fillMaxWidth().heightIn(min = 200.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            shown.isEmpty() -> OpenCodeContentUnavailable(
                SFSymbol.Magnifyingglass,
                if (query.isEmpty()) stringResource(R.string.settings_server_details_no_providers) else stringResource(R.string.settings_server_details_no_results),
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
            )
            else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
                itemsIndexed(shown, key = { _, integration -> integration.id }) { index, integration ->
                    val shape = when {
                        shown.size == 1 -> RoundedCornerShape(OpenCodeRadius.panel)
                        index == 0 -> RoundedCornerShape(topStart = OpenCodeRadius.panel, topEnd = OpenCodeRadius.panel)
                        index == shown.lastIndex -> RoundedCornerShape(bottomStart = OpenCodeRadius.panel, bottomEnd = OpenCodeRadius.panel)
                        else -> RoundedCornerShape(0.dp)
                    }
                    val isExpanded = expanded == integration.id && integration.methods.size > 1
                    Column(Modifier.padding(horizontal = 16.dp).clip(shape).background(OpenCodeTheme.colors.groupedCard)) {
                        ProviderRow(integration, isExpanded) {
                            if (integration.methods.size == 1) {
                                send(ServerDetailsFeature.Action.MethodChosen(integration, integration.methods.first()))
                            } else {
                                expanded = if (isExpanded) null else integration.id
                            }
                        }
                        if (isExpanded) {
                            integration.methods.forEach { method ->
                                SettingsDivider(inset = true)
                                MethodRow(method) { send(ServerDetailsFeature.Action.MethodChosen(integration, method)) }
                            }
                        }
                        if (index != shown.lastIndex) SettingsDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderRow(integration: OpenCodeIntegration, isExpanded: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(integration.name, style = SettingsText.title.copy(fontWeight = FontWeight.SemiBold), color = OpenCodeTheme.colors.text)
            if (integration.isConnected) {
                Text(stringResource(R.string.settings_server_details_status_connected), style = OpenCodeTextStyles.subheadline, color = SettingsTint.Green.color())
            }
        }
        val single = integration.methods.singleOrNull()
        if (single != null) {
            Text(
                single.title,
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                color = OpenCodeTheme.colors.secondaryText,
                modifier = Modifier.background(tertiarySystemFill(), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
            )
        } else {
            OpenCodeIcon(
                if (isExpanded) SFSymbol.ChevronUp else SFSymbol.ChevronDown,
                contentDescription = null,
                size = 14.dp,
                tint = OpenCodeTheme.colors.tertiaryText,
            )
        }
    }
}

@Composable
private fun MethodRow(method: OpenCodeIntegration.Method, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(start = 32.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(method.label ?: method.title, Modifier.weight(1f), style = SettingsText.title, color = OpenCodeTheme.colors.text)
        OpenCodeIcon(SFSymbol.ChevronRight, contentDescription = null, size = 12.dp, tint = OpenCodeTheme.colors.tertiaryText)
    }
}

/** “API Key” or “Sign-In”, for a method with no label of its own. */
private val OpenCodeIntegration.Method.title: String
    get() = when (this) {
        is OpenCodeIntegration.Method.Key -> localized(R.string.settings_server_details_method_api_key)
        is OpenCodeIntegration.Method.OAuth -> localized(R.string.settings_server_details_method_sign_in)
    }

val OpenCodeAccount.methodTitle: String
    get() = when (method) {
        OpenCodeAccount.Method.OAuth -> localized(R.string.settings_server_details_method_sign_in)
        OpenCodeAccount.Method.Key -> localized(R.string.settings_server_details_method_api_key)
        OpenCodeAccount.Method.External -> localized(R.string.settings_server_details_method_external)
        OpenCodeAccount.Method.Environment -> localized(R.string.settings_server_details_method_environment)
    }

/** A Console workspace, a key's variable, or nothing for “default”. */
val OpenCodeAccount.subtitle: String?
    get() {
        if (method == OpenCodeAccount.Method.Environment) return if (label.isEmpty()) null else localized(R.string.settings_server_details_key_from, label)
        return if (label.isEmpty() || label == "default") null else label
    }

// Skills

@Composable
private fun SkillsTray(skills: List<OpenCodeAutocompleteSkill>, close: () -> Unit, config: ConfigEditing) {
    val files = config.state?.skills.orEmpty().associateBy { it.id }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = if (query.isEmpty()) {
        skills
    } else {
        skills.filter { it.name.contains(query, ignoreCase = true) || (it.description ?: "").contains(query, ignoreCase = true) }
    }
    Column(Modifier.fillMaxSize()) {
        TrayHeader(stringResource(R.string.settings_server_details_skills), stringResource(R.string.settings_server_details_skills_count, skills.size), close)
        OpenCodeSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.settings_server_details_search_skills),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (config.editable) {
            TrayAddButton(stringResource(R.string.settings_server_config_add_skill)) {
                config.edit(ServerConfigFeature.Action.DocumentTapped(ConfigDocument.Kind.skill, null))
            }
        }
        if (shown.isEmpty()) {
            OpenCodeContentUnavailable(SFSymbol.BookClosed, if (query.isEmpty()) stringResource(R.string.settings_server_details_no_skills) else stringResource(R.string.settings_server_details_no_results), Modifier.fillMaxWidth().padding(vertical = 16.dp))
            return@Column
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            itemsIndexed(shown, key = { _, skill -> skill.id }) { index, skill ->
                val shape = when {
                    shown.size == 1 -> RoundedCornerShape(OpenCodeRadius.panel)
                    index == 0 -> RoundedCornerShape(topStart = OpenCodeRadius.panel, topEnd = OpenCodeRadius.panel)
                    index == shown.lastIndex -> RoundedCornerShape(bottomStart = OpenCodeRadius.panel, bottomEnd = OpenCodeRadius.panel)
                    else -> RoundedCornerShape(0.dp)
                }
                // Only the global folder's skills are files here to edit.
                val file = files[skill.id].takeIf { config.editable }
                Column(Modifier.padding(horizontal = 16.dp).clip(shape).background(OpenCodeTheme.colors.groupedCard)) {
                    Column(
                        Modifier.fillMaxWidth()
                            .then(if (file != null) Modifier.clickable { config.edit(ServerConfigFeature.Action.DocumentTapped(file.kind, file)) } else Modifier)
                            .semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            skill.name,
                            style = SettingsText.title.copy(fontFamily = OpenCodeFonts.monospace, fontWeight = FontWeight.Medium),
                            color = OpenCodeTheme.colors.text,
                        )
                        val description = skill.description
                        if (!description.isNullOrEmpty()) {
                            Text(
                                description,
                                style = OpenCodeTextStyles.subheadline,
                                color = OpenCodeTheme.colors.secondaryText,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Start,
                            )
                        }
                    }
                    if (index != shown.lastIndex) SettingsDivider()
                }
            }
        }
    }
}

// Agents

/** The server's agents; on the phone's own server, each opens its file (or a new one that overrides a built-in). */
@Composable
private fun AgentsTray(config: ConfigEditing, close: () -> Unit) {
    val state = config.state
    val agents = state?.agents.orEmpty()
    val files = state?.agentFiles.orEmpty()
    // Files the server doesn't list (yet) still show, so a new one can be fixed.
    val orphans = files.filter { file -> agents.none { it.id == file.id } }
    Column(Modifier.fillMaxSize()) {
        TrayHeader(stringResource(R.string.settings_server_config_agents), null, close)
        if (config.editable) {
            TrayAddButton(stringResource(R.string.settings_server_config_add_agent)) {
                config.edit(ServerConfigFeature.Action.DocumentTapped(ConfigDocument.Kind.agent, null))
            }
        }
        val rows: List<Triple<String, String?, (() -> Unit)?>> = agents.map { agent ->
            val file = files.firstOrNull { it.id == agent.id }
            val open: (() -> Unit)? = when {
                !config.editable -> null
                file != null -> { { config.edit(ServerConfigFeature.Action.DocumentTapped(file.kind, file)) } }
                else -> { { config.edit(ServerConfigFeature.Action.AgentOverrideTapped(agent)) } }
            }
            Triple(agent.displayName, listOfNotNull(agent.id, agent.mode, agent.description).joinToString(" · "), open)
        } + orphans.map { file ->
            Triple(file.id, file.path, if (config.editable) { { config.edit(ServerConfigFeature.Action.DocumentTapped(file.kind, file)) } } else null)
        }
        if (rows.isEmpty()) {
            OpenCodeContentUnavailable(SFSymbol.PersonCropCircle, stringResource(R.string.settings_server_config_no_agents), Modifier.fillMaxWidth().padding(vertical = 16.dp))
            return@Column
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            itemsIndexed(rows) { index, (title, subtitle, open) ->
                val shape = when {
                    rows.size == 1 -> RoundedCornerShape(OpenCodeRadius.panel)
                    index == 0 -> RoundedCornerShape(topStart = OpenCodeRadius.panel, topEnd = OpenCodeRadius.panel)
                    index == rows.lastIndex -> RoundedCornerShape(bottomStart = OpenCodeRadius.panel, bottomEnd = OpenCodeRadius.panel)
                    else -> RoundedCornerShape(0.dp)
                }
                Column(Modifier.padding(horizontal = 16.dp).clip(shape).background(OpenCodeTheme.colors.groupedCard)) {
                    Column(
                        Modifier.fillMaxWidth()
                            .then(if (open != null) Modifier.clickable(onClick = open) else Modifier)
                            .semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(title, style = SettingsText.title.copy(fontWeight = FontWeight.Medium), color = OpenCodeTheme.colors.text)
                        if (subtitle != null) {
                            Text(subtitle, style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (index != rows.lastIndex) SettingsDivider()
                }
            }
        }
    }
}
