package ltd.aibit.candywake

import android.content.*
import androidx.core.net.toUri
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ltd.aibit.candywake.ui.PixelPandaHeadCanvas
import ltd.aibit.candywake.ui.WakeDivider
import java.io.IOException

private const val WEBSITE = "https://aibit.ltd/"
private const val EMAIL = "1096961020@qq.com"
private const val PAYEE = "王*猛"
private val heartColor = Color(0xFFC52F47)
private enum class Page(val title: Int) {
    HOME(R.string.about_title), DONATE(R.string.ab_donate), VERSION(R.string.ab_version),
    LICENSES(R.string.ab_licenses), THANKS(R.string.ab_thanks), PRIVACY(R.string.ab_privacy), TEXT(R.string.ab_licenses)
}

@Composable
internal fun AboutScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var entry by rememberSaveable { mutableStateOf("") }
    var notice by rememberSaveable { mutableIntStateOf(0) }
    fun navigate(to: Page) { notice = 0; page = to }
    fun back() {
        when (page) {
            Page.HOME -> onClose()
            Page.TEXT -> navigate(Page.LICENSES)
            else -> navigate(Page.HOME)
        }
    }
    fun open(intent: Intent, error: Int) {
        try { context.startActivity(intent) }
        catch (_: ActivityNotFoundException) { notice = error }
        catch (_: SecurityException) { notice = error }
    }
    fun website() = open(Intent(Intent.ACTION_VIEW, WEBSITE.toUri()), R.string.ab_no_browser)
    val copied = stringResource(R.string.ab_copied)
    fun copy() {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(EMAIL, EMAIL))
        if (Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(context, copied, android.widget.Toast.LENGTH_SHORT).show()
    }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding()) {
                Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(page.title), Modifier.padding(horizontal = 48.dp), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    IconButton(::back, Modifier.align(Alignment.CenterStart)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.ab_back))
                    }
                }
                key(page, entry) {
                    val pulse = if (page == Page.HOME) remember { Animatable(1f) } else null
                    if (pulse != null) LaunchedEffect(pulse) {
                        pulse.animateTo(1.15f, tween(210))
                        pulse.animateTo(1f, tween(290))
                    }
                    val listState = rememberLazyListState()
                    val index = if (page == Page.LICENSES) readAboutAsset("index.tsv") else null
                    val original = if (page == Page.TEXT) readAboutAsset(entry.substringAfterLast('\t')) else null
                    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when (page) {
                            Page.HOME -> {
                                item { Box(Modifier.size(84.dp)) { PixelPandaHeadCanvas(false) } }
                                item { Text(stringResource(R.string.ab_chinese_name), style = MaterialTheme.typography.headlineSmall) }
                                item { Text(stringResource(R.string.ab_brand)) }
                                item { Caption(R.string.ab_motto) }
                                item { AboutCard {
                                    AboutRow(Page.DONATE, Icons.Default.Favorite, ::navigate, pulse?.value ?: 1f)
                                    WakeDivider()
                                    AboutRow(Page.VERSION, Icons.Default.Info, ::navigate)
                                    WakeDivider()
                                    AboutRow(Page.LICENSES, Icons.Default.Code, ::navigate)
                                    WakeDivider()
                                    AboutRow(Page.THANKS, Icons.Default.VolunteerActivism, ::navigate)
                                } }
                                item { Caption(R.string.ab_simple) }
                                item { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    for (link in listOf(R.string.ab_site, R.string.ab_privacy, R.string.ab_feedback)) {
                                        if (link != R.string.ab_site) Text(stringResource(R.string.ab_dot))
                                        TextButton(modifier = Modifier.weight(1f), onClick = {
                                            when (link) {
                                                R.string.ab_site -> website()
                                                R.string.ab_privacy -> navigate(Page.PRIVACY)
                                                else -> open(Intent(Intent.ACTION_SENDTO, "mailto:$EMAIL".toUri()), R.string.ab_no_mail)
                                            }
                                        }) { Caption(link) }
                                    }
                                } }
                                item { Caption(R.string.ab_open) }
                            }
                            Page.DONATE -> item { AboutCard {
                                Icon(Icons.Default.Favorite, null, Modifier.size(64.dp), tint = heartColor)
                                Text(stringResource(R.string.ab_drink), style = MaterialTheme.typography.titleLarge)
                                Text(stringResource(R.string.ab_story))
                                WakeDivider()
                                Caption(R.string.ab_account)
                                Text(EMAIL)
                                Text(stringResource(R.string.ab_payee, PAYEE))
                                TextButton(::copy) { Text(stringResource(R.string.ab_copy)) }
                                Text(stringResource(R.string.ab_payment))
                                Caption(R.string.ab_voluntary)
                            } }
                            Page.VERSION -> item { AboutCard {
                                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                                val version = remember { try {
                                    context.packageManager.getPackageInfo(context.packageName, 0).versionName
                                } catch (_: android.content.pm.PackageManager.NameNotFoundException) { null } }
                                Text(version ?: stringResource(R.string.ab_unavailable))
                                TextButton(::website) { Text(stringResource(R.string.ab_check)) }
                            } }
                            Page.THANKS, Page.PRIVACY -> item { AboutCard {
                                Text(stringResource(if (page == Page.THANKS) R.string.ab_credits else R.string.ab_policy))
                            } }
                            Page.LICENSES -> {
                                item {
                                    AboutCard {
                                        Text(
                                            text = stringResource(R.string.ab_project_license),
                                            textAlign = TextAlign.Center
                                        )

                                        WakeDivider()

                                        ListItem(
                                            headlineContent = {
                                                Text("Apache License 2.0")
                                            },
                                            trailingContent = {
                                                Icon(
                                                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                                    null
                                                )
                                            },
                                            modifier = Modifier.clickable {
                                                entry = "CandyWake\tApache-2.0\tApache-2.0.txt"
                                                navigate(Page.TEXT)
                                            }
                                        )
                                    }
                                }

                                item {
                                    Caption(R.string.ab_third_party_licenses)
                                }
                                items(index.orEmpty().lineSequence().filter { it.contains('\t') }.toList()) { row ->
                                    AboutCard { ListItem(headlineContent = { Text(row.substringBefore('\t')) },
                                        supportingContent = { Text(row.split('\t')[1]) },
                                        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                                        modifier = Modifier.clickable { entry = row; navigate(Page.TEXT) }) }
                                }
                            }
                            Page.TEXT -> {
                                item { Text(entry.substringBefore('\t'), style = MaterialTheme.typography.titleMedium) }
                                items(original.orEmpty().split("\n\n")) { Text(it, Modifier.fillMaxWidth()) }
                            }
                        }
                        if (notice != 0) item {
                            Caption(notice)
                            if (notice == R.string.ab_no_mail) TextButton(::copy) { Text(stringResource(R.string.ab_copy)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun readAboutAsset(file: String): String? {
    val context = LocalContext.current
    val failure = stringResource(R.string.ab_unavailable)
    val text by produceState<String?>(null, file) {
        value = withContext(Dispatchers.IO) {
            try {
                file.split('|').joinToString("\n\n") { path ->
                    context.assets.open("licenses/$path").bufferedReader().use { it.readText() }
                }
            }
            catch (_: IOException) { failure }
        }
    }
    if (text == failure && file == "index.tsv") Text(failure)
    return text
}

@Composable
private fun AboutCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun Caption(id: Int) = Text(stringResource(id), style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

@Composable
private fun AboutRow(page: Page, icon: ImageVector, navigate: (Page) -> Unit, scale: Float = 1f) {
    val tint = if (page == Page.DONATE) MaterialTheme.colorScheme.error else LocalContentColor.current
    Row(Modifier.fillMaxWidth().clickable { navigate(page) }.heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.scale(scale), tint = tint)
        Text(stringResource(page.title), Modifier.weight(1f), color = tint)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
    }
}
