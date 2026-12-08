package app.pocketpilot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.pocketpilot.R
import app.pocketpilot.designsystem.LiquidGlassBentoCard
import app.pocketpilot.server.RelayCredential
import app.pocketpilot.server.relay.RelayPrincipals

/** Settings card for the two relay credentials: show, copy, revoke, and issue again. */
@Composable
internal fun RelayCredentialsCard(
    credentials: List<RelayCredential>,
    /** The MCP URL a computer uses. The phone's own loopback URL when no remote host is up. */
    url: String,
    onRevoke: (String) -> Unit,
    onIssue: (String) -> Unit,
) {
    val context = LocalContext.current
    LiquidGlassBentoCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.relay_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.relay_explainer), style = MaterialTheme.typography.bodySmall)
            credentials.sortedBy { it.name }.forEach { credential ->
                RelayRow(credential, onRevoke, onIssue) { token -> copySecret(context, token) }
            }
            val claude = credentials.firstOrNull { it.name == RelayPrincipals.CLAUDE }?.token
            Text(stringResource(R.string.relay_command), style = MaterialTheme.typography.titleSmall)
            if (claude == null) {
                Text(stringResource(R.string.relay_no_token), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    relayClaudeCommand(url, "<token>"),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { copySecret(context, relayClaudeCommand(url, claude)) }) {
                    Text(stringResource(R.string.connect_copy))
                }
            }
        }
    }
}

@Composable
private fun RelayRow(
    credential: RelayCredential,
    onRevoke: (String) -> Unit,
    onIssue: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    var visible by rememberSaveable(credential.name) { mutableStateOf(false) }
    val token = credential.token
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(credential.name, style = MaterialTheme.typography.bodyLarge)
        Text(
            when {
                token == null -> stringResource(R.string.relay_revoked)
                visible -> token
                else -> "•".repeat(MASKED)
            },
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (token != null) {
                TextButton(onClick = { visible = !visible }) {
                    Text(stringResource(if (visible) R.string.token_hide else R.string.token_show))
                }
                TextButton(onClick = { onCopy(token) }) { Text(stringResource(R.string.token_copy)) }
                TextButton(onClick = { onRevoke(credential.name) }) { Text(stringResource(R.string.relay_revoke)) }
            } else {
                TextButton(onClick = { onIssue(credential.name) }) { Text(stringResource(R.string.relay_issue)) }
            }
        }
    }
}

/**
 * Registers the relay with Claude Code for this directory only (`--scope local`).
 * That entry is stored in the user profile under this directory's path, not in the project tree.
 */
internal fun relayClaudeCommand(
    url: String,
    token: String,
): String = "claude mcp add --scope local --transport http pocketpilot-relay $url --header \"Authorization: Bearer $token\""

private const val MASKED = 24
