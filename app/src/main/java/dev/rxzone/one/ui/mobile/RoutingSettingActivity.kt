package dev.rxzone.one.ui.mobile

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rxzone.one.R
import dev.rxzone.one.ui.mobile.base.HelperBaseComponentActivity
import dev.rxzone.one.ui.mobile.compose.AppTopBar

class RoutingSettingActivity : HelperBaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        RoutingSettingScreen(
            onBackClick = { finish() },
            onOpenRoutingRules = { startActivity(Intent(this, RoutingRulesActivity::class.java)) },
            onOpenRoutingData = { startActivity(Intent(this, RoutingDataActivity::class.java)) }
        )
    }
}

@Composable
fun RoutingSettingScreen(
    onBackClick: () -> Unit,
    onOpenRoutingRules: () -> Unit,
    onOpenRoutingData: () -> Unit
) {
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.routing_settings_title),
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            RoutingNavigationItem(
                iconRes = R.drawable.ic_database_24dp,
                titleRes = R.string.routing_data_title,
                onClick = onOpenRoutingData
            )
            RoutingNavigationItem(
                iconRes = R.drawable.ic_route_24dp,
                titleRes = R.string.routing_rules_title,
                onClick = onOpenRoutingRules
            )
            RoutingNavigationItem(
                iconRes = R.drawable.ic_dns_24dp,
                titleRes = R.string.routing_dns_title,
                onClick = null
            )
        }
    }
}

@Composable
private fun RoutingNavigationItem(
    iconRes: Int,
    titleRes: Int,
    onClick: (() -> Unit)?
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(end = 10.dp)
                    .size(22.dp)
            )
            Text(
                text = stringResource(titleRes),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (onClick != null) {
                Icon(
                    imageVector = Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}
