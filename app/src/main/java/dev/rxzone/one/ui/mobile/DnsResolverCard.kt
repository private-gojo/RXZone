package dev.rxzone.one.ui.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.rxzone.one.R

/**
 * One resolver group: a fixed primary field plus any number of removable fallbacks.
 * The list is stored in the same comma-separated preference the core already reads.
 */
@Composable
internal fun DnsResolverCard(
    titleRes: Int,
    hintRes: Int,
    infoRes: Int,
    stored: String,
    onStoredChange: (String) -> Unit,
    isValid: (String) -> Boolean,
    invalidRes: Int,
    enabled: Boolean = true
) {
    // ArrayList keeps the rows (including blank ones being typed) across rotation.
    var rows by rememberSaveable {
        mutableStateOf(ArrayList(stored.split(",").map { it.trim() }))
    }
    val focusManager = LocalFocusManager.current
    var showInfo by rememberSaveable { mutableStateOf(false) }

    fun commit(next: ArrayList<String>) {
        rows = next
        onStoredChange(next.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(titleRes),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                IconButton(onClick = { showInfo = true }) {
                    Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.routing_dns_info))
                }
            }
            Text(
                text = stringResource(hintRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            rows.forEachIndexed { index, value ->
                val invalid = value.isNotBlank() && !isValid(value.trim())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { typed ->
                            commit(ArrayList(rows).also { it[index] = typed })
                        },
                        modifier = Modifier.weight(1f),
                        enabled = enabled,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                        isError = invalid,
                        label = {
                            Text(
                                stringResource(
                                    if (index == 0) R.string.routing_dns_primary
                                    else R.string.routing_dns_fallback
                                )
                            )
                        },
                        supportingText = if (invalid) {
                            { Text(stringResource(invalidRes)) }
                        } else null
                    )
                    if (index > 0) {
                        IconButton(
                            onClick = { commit(ArrayList(rows).also { it.removeAt(index) }) },
                            enabled = enabled
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_delete_24dp),
                                contentDescription = stringResource(R.string.routing_dns_remove)
                            )
                        }
                    }
                }
            }
            TextButton(
                onClick = { commit(ArrayList(rows).also { it.add("") }) },
                enabled = enabled
            ) {
                Icon(painterResource(R.drawable.ic_add_24dp), contentDescription = null)
                Text(
                    text = stringResource(R.string.routing_dns_add_fallback),
                    modifier = Modifier.padding(start = 6.dp)
                )
            }
        }
    }

    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(stringResource(titleRes)) },
            text = { Text(stringResource(infoRes)) },
            confirmButton = {
                TextButton(onClick = { showInfo = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}
